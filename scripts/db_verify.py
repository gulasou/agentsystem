import argparse
from pathlib import Path

from ops import run, verify


def main(args):
    return dict(ok=True, verified=list(verify(args.manifest)))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--manifest", required=True, type=Path)
    parser.add_argument("--json", action="store_true")
    run(main, parser.parse_args())
