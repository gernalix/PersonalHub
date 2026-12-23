SELECT count(DISTINCT p.uuid) AS places, count(e.id) AS events,
 count(DISTINCT e.session_uuid) AS sessions,
 sum(e.event_type='CHECK_IN') AS arrivals, sum(e.event_type='CHECK_OUT') AS departures,
 max(CASE WHEN e.event_type='CHECK_OUT' THEN e.timestamp END) > min(CASE WHEN e.event_type='CHECK_IN' THEN e.timestamp END) AS ordered,
 sum(CASE WHEN e.lat IS NOT NULL OR e.lon IS NOT NULL THEN 1 ELSE 0 END) AS locations
 FROM places AS p LEFT JOIN place_events AS e ON e.place_id=p.uuid WHERE p.nickname='RabbitPlace42';
