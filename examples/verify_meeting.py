"""Exercise a cold, scoped match with two public images duplicated as load fixtures."""
import argparse
import time
from pathlib import Path
from tempfile import TemporaryDirectory
from urllib.request import urlopen
from uuid import uuid4

import cv2
import numpy as np

from meeting import connect

ASTRONAUT = (
    "https://raw.githubusercontent.com/scikit-image/scikit-image/"
    "v0.24.0/skimage/data/astronaut.png"
)
HOPPER = (
    "https://raw.githubusercontent.com/matplotlib/matplotlib/"
    "v3.10.0/lib/matplotlib/mpl-data/sample_data/grace_hopper.jpg"
)


def image(url):
    with urlopen(url, timeout=30) as source:
        encoded = np.frombuffer(source.read(), dtype=np.uint8)
    decoded = cv2.imdecode(encoded, cv2.IMREAD_COLOR)
    if decoded is None:
        raise ValueError(f"Cannot decode {url}")
    return cv2.resize(decoded, (320, 320))


def jpeg(path, data):
    if not cv2.imwrite(str(path), data):
        raise ValueError("JPEG encoding failed")
    return path.resolve().as_uri()


def verify(args, directory):
    left = image(ASTRONAUT)
    right = image(HOPPER)
    portrait = jpeg(directory / "portrait.jpg", left)
    other = jpeg(directory / "other.jpg", right)
    group = jpeg(directory / "meeting.jpg", cv2.hconcat([left, right]))

    run = str(uuid4())
    prefix = run + ":"
    with connect(args.uri) as driver, driver.session() as session:
        start = time.perf_counter()
        for offset in range(0, args.size, 100):
            batch = [{"id": prefix + str(i), "portrait": portrait if i == 0 else other}
                     for i in range(offset, min(offset + 100, args.size))]
            session.run(
                "UNWIND $rows AS row CREATE (:Person {id:row.id, portrait:blob(row.portrait), run:$run})",
                rows=batch, run=run,
            ).consume()
        for offset in range(0, args.size, 100):
            batch = [{"id": prefix + str(i), "image": group if i == 0 else other}
                     for i in range(offset, min(offset + 100, args.size))]
            session.run(
                "UNWIND $rows AS row CREATE (:Event {id:row.id, image:blob(row.image), run:$run})",
                rows=batch, run=run,
            ).consume()
        session.run(
            """
            CREATE (o:Organization {id:$office})
            WITH o
            UNWIND $members AS member
            MATCH (p:Person {id:member})
            CREATE (p)-[:WORKS_AT]->(o)
            """,
            office=run, members=[prefix + str(i) for i in range(min(30, args.size))],
        ).consume()

        loaded = time.perf_counter()
        matches = session.run(
            """
            MATCH (:Event {id:$id})-[:DEPICTS]->(p:Person)
                  -[:WORKS_AT]->(:Organization {id:$office})
            RETURN DISTINCT p.id AS person
            """,
            id=prefix + "0", office=run,
        ).value()
        matched = time.perf_counter()
        # The montage contains both source portraits, so every scoped demo record
        # matches. The accompanying absence test uses only the second portrait.
        assert set(matches) == {prefix + str(i) for i in range(min(30, args.size))}
        exists_query = """
            MATCH (a:Event {id:$event}), (p:Person {id:$person})
            RETURN EXISTS { MATCH (a)-[:DEPICTS]->(p) } AS appears
        """
        assert session.run(exists_query, event=prefix + "0", person=prefix + "0").single()["appears"]
        assert not session.run(exists_query, event=prefix + "1", person=prefix + "0").single()["appears"]
        print(f"{args.size} people + {args.size} events; {len(matches)} scoped matches")
        print(f"Load: {loaded - start:.3f}s; first scoped query: {matched - loaded:.3f}s")
        print(f"From initial insert through first result: {matched - start:.3f}s")
        print("Positive and negative queries passed")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--uri", default="bolt://127.0.0.1:7687")
    parser.add_argument("--size", type=int, default=1000)
    parser.add_argument(
        "--imports", type=Path, default=Path(__file__).resolve().parents[1] / "blob-import",
        help="A directory allowed by the server's blob_sources.allowed_file_paths",
    )
    args = parser.parse_args()
    if args.size < 2:
        parser.error("--size must be at least 2")
    args.imports.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(prefix="meeting-", dir=args.imports) as directory:
        verify(args, Path(directory))


if __name__ == "__main__":
    main()
