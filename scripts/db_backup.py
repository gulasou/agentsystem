import argparse
import os

from ops import backup, run


def main(args):
    manifest = backup(args.output_dir, args.tag, args.verify, args.retention_days, args.include_media)
    return dict(ok=True, manifest=str(manifest), verified=bool(args.verify or args.retention_days))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--output-dir", default=os.getenv("RAG_BACKUP_DIR"))
    parser.add_argument("--tag", default="backup")
    parser.add_argument("--verify", action="store_true")
    parser.add_argument('--include-media', action='store_true')
    parser.add_argument("--retention-days", type=int)
    run(main, parser.parse_args())
