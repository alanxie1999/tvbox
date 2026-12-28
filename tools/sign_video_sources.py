#!/usr/bin/env python3
"""Sign the default TVBox video source catalog for alanxie1999/tvbox.

Reads the built-in source list (or --catalog), validates it the same way the
upstream publish tool did, signs the payload with the local catalog signing
key via openssl (SHA256withRSA), and writes video-sources-catalog.json in the
repository root. The app fetches that file from
https://raw.githubusercontent.com/alanxie1999/tvbox/main/video-sources-catalog.json
and verifies it against the public key embedded in VideoSourceCatalogRepository.

The private key must never be committed to git.
"""

import argparse
import base64
import json
import re
import subprocess
import sys
from pathlib import Path
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_CATALOG = ROOT / "app/src/main/resources/tvbox/default-video-sources.json"
DEFAULT_KEY = Path.home() / "workspace/tvbox-signing/catalog-signing-key.pem"
DEFAULT_OUTPUT = ROOT / "video-sources-catalog.json"


def validate(catalog: dict) -> None:
    if type(catalog.get("revision")) is not int or catalog["revision"] <= 0:
        raise SystemExit("Invalid catalog revision")
    sources = catalog.get("sources")
    if not isinstance(sources, list) or not 1 <= len(sources) <= 100:
        raise SystemExit("Invalid source count")
    known = set()
    for line in sources:
        line_id, name, urls = line["id"], line["name"], line["baseUrls"]
        if (
            not re.fullmatch(r"[a-z0-9_-]{1,48}", line_id)
            or line_id.startswith("custom_")
            or line_id in known
            or not name.strip()
            or len(name) > 60
            or any(ord(c) < 32 or 127 <= ord(c) <= 159 for c in name)
            or not 1 <= len(urls) <= 4
        ):
            raise SystemExit("Invalid source record: " + line_id)
        for raw_url in urls:
            url = urlsplit(raw_url)
            if (
                len(raw_url) > 512
                or url.scheme != "https"
                or not url.hostname
                or url.username is not None
                or url.password is not None
                or url.query
                or url.fragment
                or not raw_url.endswith("/")
            ):
                raise SystemExit("Invalid HTTPS address for: " + line_id)
            _ = url.port
        known.add(line_id)


def main() -> None:
    parser = argparse.ArgumentParser(
        description="Sign the TVBox default video source catalog (local, no server publish)"
    )
    parser.add_argument("--catalog", type=Path, default=DEFAULT_CATALOG,
                        help="source list JSON (default: built-in default-video-sources.json)")
    parser.add_argument("--key", type=Path, default=DEFAULT_KEY,
                        help="catalog signing private key PEM (never commit it)")
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT,
                        help="signed catalog output (default: <repo>/video-sources-catalog.json)")
    parser.add_argument("--revision", type=int, default=None,
                        help="override the revision written into the signed payload")
    args = parser.parse_args()

    if not args.key.is_file():
        raise SystemExit(f"Signing key not found: {args.key}")

    catalog = json.loads(args.catalog.read_bytes().decode("utf-8-sig"))
    if args.revision is not None:
        catalog["revision"] = args.revision
    validate(catalog)

    # Payload bytes are exactly what the app verifies the signature against.
    payload = json.dumps(catalog, ensure_ascii=False, indent=2).encode("utf-8") + b"\n"
    if len(payload) > 65_536:
        raise SystemExit("Catalog payload too large")

    signature = subprocess.check_output(
        ["openssl", "dgst", "-sha256", "-sign", str(args.key)], input=payload
    )
    document = json.dumps(
        {
            "payload": base64.b64encode(payload).decode("ascii"),
            "signature": base64.b64encode(signature).decode("ascii"),
        },
        separators=(",", ":"),
    ).encode("ascii") + b"\n"
    args.output.write_bytes(document)
    print(
        "Signed revision", catalog["revision"],
        "with", len(catalog["sources"]), "sources ->", args.output,
    )


if __name__ == "__main__":
    sys.exit(main())
