"""Insert original photographs, then query a derived relationship over Bolt."""
import argparse
import os
from uuid import uuid4

from neo4j import GraphDatabase


def connect(uri):
    user = os.environ.get("PANDADB_USER")
    auth = (user, os.environ["PANDADB_PASSWORD"]) if user else None
    return GraphDatabase.driver(uri, auth=auth)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("portrait", help="Reference image URL or path relative to the server import directory")
    parser.add_argument("meeting_photo", help="Meeting photo URL or path relative to the server import directory")
    parser.add_argument("--name", default="张敏")
    parser.add_argument("--uri", default="bolt://127.0.0.1:7687")
    args = parser.parse_args()
    person = f"person-{uuid4()}"
    event = f"event-{uuid4()}"
    organization = f"office-{uuid4()}"

    with connect(args.uri) as driver, driver.session() as session:
        session.run(
            """
            CREATE (p:Person {id:$person, name:$name, portrait:BLOB.load($portrait)})
                   -[:WORKS_AT]->(:Organization {id:$organization}),
                   (:Event {id:$event, image:BLOB.load($image)})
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
                   EXISTS { MATCH (a)-[:CONTAINS]->(p) } AS appears
            """,
            event=event,
            person=person,
        ).single()
        print(record.data())
        names = session.run(
            """
            MATCH (:Event {id:$event})-[:CONTAINS]->(p:Person)
                  -[:WORKS_AT]->(:Organization {id:$organization})
            RETURN DISTINCT p.name AS name
            """,
            event=event,
            organization=organization,
        ).value()
        print({"organizationMatches": names})


if __name__ == "__main__":
    main()
