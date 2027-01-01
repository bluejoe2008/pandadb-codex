// Who matches the reference portraits in each event photograph?
MATCH (event:Event {demoId: 'repo-event-demo'})-[:CONTAINS]->(person:Person {demoId: 'repo-event-demo'})
RETURN event.name AS event, event.photoFile AS photo, person.name AS person
ORDER BY photo, person;

// Which people in the data team appear in the NDBC2020 photograph?
MATCH (event:Event {demoId: 'repo-event-demo', name: '参加NDBC2020'})
      -[:CONTAINS]->(person:Person)-[:WORKS_AT]->(team:Organization {id: 'repo-event-demo-data'})
RETURN event.name AS event, event.photoFile AS photo, person.name AS person, team.name AS team
ORDER BY photo, person;

// In which photographs does zihao appear? Keep rows that do not contain a match.
MATCH (event:Event {demoId: 'repo-event-demo'}),
      (person:Person {id: 'repo-event-demo-p02'})
RETURN event.photoFile AS photo, event.name AS event, person.name AS person,
       EXISTS { MATCH (event)-[:CONTAINS]->(person) } AS appears
ORDER BY photo;
