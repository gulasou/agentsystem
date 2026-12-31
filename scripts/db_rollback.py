import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import shutil
from tempfile import TemporaryDirectory

from ops import backup, check, digest, inspect_db, media_files, production, run, verify


def main(args):
    manifest = args.manifest.resolve()
    sources = verify(manifest, args.include_media)
    files = json.loads(manifest.read_text(encoding='utf-8')).get('media_files')
    targets = production.databases()
    check(sources.keys() == targets.keys())
    check(not {path.resolve() for path in targets.values()}.intersection(sources.values()))
    if files is not None:
        root = production.media_root()
        check(media_files(manifest.parent / 'media', sources) == files)
        check(not manifest.is_relative_to(root))
        existing = media_files(root, targets, check_references=False)
    if not args.confirm_restore:
        return dict(ok=True, dry_run=True, targets={role: path.name for role, path in targets.items()})
    emergency = backup(os.getenv("RAG_BACKUP_DIR") or manifest.parent.parent, "pre-rollback",
                       include_media=files is not None, emergency=True)
    staged = {}
    with ExitStack() as stack:
        if files is not None:
            root.mkdir(parents=True, exist_ok=True)
            stage = Path(stack.enter_context(TemporaryDirectory(dir=root)))
            for name, sha in files.items():
                (stage / name).parent.mkdir(exist_ok=True)
                shutil.copyfile(manifest.parent / 'media' / name, stage / name)
                check(digest(stage / name) == sha)
        for role, target in targets.items():
            temp = stack.enter_context(TemporaryDirectory(dir=target.parent))
            staged[role] = Path(temp) / "restore.db"
            shutil.copyfile(sources[role], staged[role])
            shutil.copymode(target, staged[role])
            check(digest(staged[role]) == digest(sources[role]))
            check(inspect_db(staged[role], True) == inspect_db(sources[role]))
        verify(manifest)
        for role, target in targets.items():
            os.replace(staged[role], target)
            for suffix in ("-wal", "-shm", "-journal"):
                Path(str(target) + suffix).unlink(missing_ok=True)
            check(inspect_db(target, True) == inspect_db(sources[role]))
        if files is not None:
            for name in files:
                (root / name).parent.mkdir(exist_ok=True)
                os.replace(stage / name, root / name)
            for name in existing.keys() - files.keys():
                (root / name).unlink()
            check(media_files(root, targets) == files)
    return dict(ok=True, emergency_manifest=str(emergency), restored=list(targets))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--manifest", required=True, type=Path)
    parser.add_argument('--include-media', action='store_true')
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--dry-run", action="store_true")
    mode.add_argument("--confirm-restore", action="store_true")
    run(main, parser.parse_args())
