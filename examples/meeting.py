"""Insert original photographs, then query a derived relationship over Bolt."""
import argparse
import mimetypes
import os
from pathlib import Path
from uuid import uuid4

from neo4j import GraphDatabase


def blob(path):
    media_type, _ = mimetypes.guess_type(path)
    if not media_type or not media_type.startswith("image/"):
        raise ValueError(f"Expected a supported image file: {path}")
    return {"$type": "BLOB", "content": path.read_bytes(), "mimeType": media_type}


def connect(uri):
    user = os.environ.get("PANDADB_USER")
    auth = (user, os.environ["PANDADB_PASSWORD"]) if user else None
    return GraphDatabase.driver(uri, auth=auth)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("portrait", type=Path)
    parser.add_argument("meeting_photo", type=Path)
    parser.add_argument("--name", default="张敏")
    parser.add_argument("--uri", default="bolt://127.0.0.1:7687")
    args = parser.parse_args()
    person = f"person-{uuid4()}"
    photo = f"photo-{uuid4()}"
    organization = f"office-{uuid4()}"

    with connect(args.uri) as driver, driver.session() as session:
        session.run(
            """
            CREATE (p:Person {id:$person, name:$name, portrait:$portrait})
                   -[:WORKS_AT]->(:Organization {id:$organization}),
                   (:Photo {id:$photo, image:$image})
            """,
            person=person,
            name=args.name,
            portrait=blob(args.portrait),
            organization=organization,
            photo=photo,
            image=blob(args.meeting_photo),
        ).consume()
        record = session.run(
            """
            MATCH (a:Photo {id:$photo}), (p:Person {id:$person})
            RETURN p.name AS name,
                   EXISTS { MATCH (a)-[:DEPICTS]->(p) } AS appears
            """,
            photo=photo,
            person=person,
        ).single()
        print(record.data())
        names = session.run(
            """
            MATCH (:Photo {id:$photo})-[:DEPICTS]->(p:Person)
                  -[:WORKS_AT]->(:Organization {id:$organization})
            RETURN DISTINCT p.name AS name
            """,
            photo=photo,
            organization=organization,
        ).value()
        print({"organizationMatches": names})


if __name__ == "__main__":
    main()
