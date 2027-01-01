// Load the five JPEGs over HTTPS from the public PandaDB website.
// Team names and team membership are demonstration metadata.
OPTIONAL MATCH (existing:Event {id: 'repo-event-demo-review-1'})
WITH existing WHERE existing IS NULL
CREATE
  (review1:Event {
    id: 'repo-event-demo-review-1', demoId: 'repo-event-demo',
    name: '参加NDBC2020',
    photoFile: 'photo1.jpg', image: IMAGE.load('https://pandadb.conodata.cn/assets/photo-demo/photo1.jpg')
  }),
  (:Event {
    id: 'repo-event-demo-review-2', demoId: 'repo-event-demo',
    name: '技术研讨课',
    photoFile: 'photo2.jpg', image: IMAGE.load('https://pandadb.conodata.cn/assets/photo-demo/photo2.jpg')
  }),
  (:Event {
    id: 'repo-event-demo-exchange', demoId: 'repo-event-demo',
    name: '技术小组合影',
    photoFile: 'photo5.jpg', image: IMAGE.load('https://pandadb.conodata.cn/assets/photo-demo/photo5.jpg')
  }),
  (p01:Person {
    id: 'repo-event-demo-p01', demoId: 'repo-event-demo',
    name: 'bluejoe', portrait: IMAGE.load('https://pandadb.conodata.cn/assets/photo-demo/photo3.jpg')
  }),
  (p02:Person {
    id: 'repo-event-demo-p02', demoId: 'repo-event-demo',
    name: 'zihao', portrait: IMAGE.load('https://pandadb.conodata.cn/assets/photo-demo/photo4.jpg')
  }),
  (p01)-[:WORKS_AT]->(:Organization {id: 'repo-event-demo-research', name: '研发组'}),
  (p02)-[:WORKS_AT]->(:Organization {id: 'repo-event-demo-data', name: '数据组'})
RETURN review1.demoId AS demo;

// Refresh the event names when this example was loaded before.
UNWIND [
  {id: 'repo-event-demo-review-1', name: '参加NDBC2020'},
  {id: 'repo-event-demo-review-2', name: '技术研讨课'},
  {id: 'repo-event-demo-exchange', name: '技术小组合影'}
] AS row
MATCH (event:Event {id: row.id, demoId: 'repo-event-demo'})
SET event.name = row.name;
