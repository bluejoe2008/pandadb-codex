"""Insert original photographs, then query a derived relationship over Bolt."""
import argparse
import os
from pathlib import Path
from urllib.parse import urlsplit
from uuid import uuid4

from neo4j import GraphDatabase


def image_url(value):
    return value if urlsplit(value).scheme else Path(value).resolve().as_uri()


def connect(uri):
    user = os.environ.get("PANDADB_USER")
    auth = (user, os.environ["PANDADB_PASSWORD"]) if user else None
    return GraphDatabase.driver(uri, auth=auth)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("portrait", type=image_url, help="Reference image URL or server-readable path")
    parser.add_argument("meeting_photo", type=image_url, help="Meeting photo URL or server-readable path")
    parser.add_argument("--name", default="张敏")
    parser.add_argument("--uri", default="bolt://127.0.0.1:7687")
    args = parser.parse_args()
    person = f"person-{uuid4()}"
    event = f"event-{uuid4()}"
    organization = f"office-{uuid4()}"

    with connect(args.uri) as driver, driver.session() as session:
        session.run(
            """
            CREATE (p:Person {id:$person, name:$name, portrait:blob($portrait)})
                   -[:WORKS_AT]->(:Organization {id:$organization}),
                   (:Event {id:$event, image:blob($image)})
            """,
            person=person,
            name=args.name,
            portrait=args.portrait,
            organization=organization,
            event=event,
            image=args.meeting_photo,
        ).consume()
        record = session.run(
            """
            MATCH (a:Event {id:$event}), (p:Person {id:$person})
            RETURN p.name AS name,
                   EXISTS { MATCH (a)-[:DEPICTS]->(p) } AS appears
            """,
            event=event,
            person=person,
        ).single()
        print(record.data())
        names = session.run(
            """
            MATCH (:Event {id:$event})-[:DEPICTS]->(p:Person)
                  -[:WORKS_AT]->(:Organization {id:$organization})
            RETURN DISTINCT p.name AS name
            """,
            event=event,
            organization=organization,
        ).value()
        print({"organizationMatches": names})


if __name__ == "__main__":
    main()
