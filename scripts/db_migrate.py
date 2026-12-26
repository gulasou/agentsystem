import argparse
import os
from pathlib import Path
from tempfile import TemporaryDirectory

from ops import backup, check, migrate, production, run, snapshot, verify


def main(args):
    paths = production.databases()
    if args.dry_run:
        with TemporaryDirectory() as temp:
            copies = {role: Path(temp) / (role + ".db") for role in paths}
            for role, source in paths.items():
                snapshot(source, copies[role])
            return dict(ok=True, dry_run=True, changes=migrate(copies))
    manifest = args.backup_manifest or backup(args.backup_dir or os.getenv("RAG_BACKUP_DIR"), "pre-migrate")
    check(verify(manifest).keys() == paths.keys())
    return dict(ok=True, manifest=str(manifest), changes=migrate(paths))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--dry-run", action="store_true")
    mode.add_argument("--apply", action="store_true")
    target = parser.add_mutually_exclusive_group()
    target.add_argument("--backup-dir", type=Path)
    target.add_argument("--backup-manifest", type=Path)
    run(main, parser.parse_args())
