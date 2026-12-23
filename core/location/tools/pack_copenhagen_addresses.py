"""Pack a public Copenhagen WFS export. This offline tool never runs during a build.

See core/location/ADDRESSES.md for attribution, export parameters and update checks.
"""

import argparse
import csv
import gzip
from collections import defaultdict
from pathlib import Path
import re


def pack(files: list[Path], expected: int) -> bytes:
    streets = defaultdict(dict)
    for path in files:
        with path.open(encoding="utf-8-sig", newline="") as source:
            for row in csv.DictReader(source):
                road, district = row["vejnavn"], row["postdistrikt"]
                postcode = row["postnummer"]
                number, letter = row["husnummer"], row["husbogstav"]
                lat, lon = row["latitude"], row["longitude"]
                if not (road.strip() and district.strip() and re.fullmatch(r"[0-9]{4}", postcode)
                        and not any(c in road + district for c in "\t\r\n")
                        and re.fullmatch(r"[1-9][0-9]*", number)
                        and re.fullmatch(r"[A-ZÆØÅ]?", letter)
                        and 55.56 < float(lat) < 55.81 and 12.4 < float(lon) < 12.77):
                    raise ValueError(f"Unexpected address in {path.name}")
                houses = streets[road, f"{postcode} {district}"]
                key = int(number), letter
                if key in houses:
                    raise ValueError(f"Duplicate entrance on {road}")
                houses[key] = f"{number}{letter},{lat},{lon}"

    count = sum(map(len, streets.values()))
    if count != expected or count <= 0:
        raise ValueError(f"Expected {expected} current addresses, got {count}")
    lines = []
    for (road, district), houses in sorted(streets.items()):
        entries = " ".join(houses[key] for key in sorted(houses))
        lines.append(f"{road}\t{district}\t{entries}\n")
    return gzip.compress("".join(lines).encode("utf-8"), compresslevel=9, mtime=0)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--count", type=int, required=True, help="WFS numberMatched for current entrances")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("exports", type=Path, nargs="+")
    args = parser.parse_args()
    content = pack(args.exports, args.count)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_bytes(content)
    print(f"Packed {args.count} public addresses in {len(content)} bytes")
