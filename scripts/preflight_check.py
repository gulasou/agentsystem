import argparse
import os

from ops import production, run


def main(args):
    errors = production.preflight(args.env)
    return dict(ok=not errors, errors=errors)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--env", default=os.getenv("RAG_ENV", "production"), choices=("development", "staging", "production"))
    parser.add_argument("--json", action="store_true")
    run(main, parser.parse_args())
