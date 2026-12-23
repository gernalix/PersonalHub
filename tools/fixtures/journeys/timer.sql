SELECT
 (SELECT count(*) FROM quick_event_entries WHERE title='RabbitEvent41' AND deleted_at_ms IS NULL) AS events,
 (SELECT count(*) FROM since_when_counters WHERE title='RabbitEvent41') AS counters,
 (SELECT count(*) FROM quick_event_entries AS e JOIN hub_entities AS h ON h.local_table='quick_event_entries' AND h.local_key=CAST(e.id AS TEXT) AND h.lifecycle='ACTIVE'
 JOIN since_when_counters AS s ON s.source_entity_id=h.canonical_id AND s.source_entity_type='timer/quick_event_entry' AND s.initial_timestamp=e.timestamp_ms
 WHERE s.source_timestamp_field='event_date' AND s.mode='SINCE_WHEN' AND e.title='RabbitEvent41' AND e.deleted_at_ms IS NULL AND s.title=e.title) AS exact_links;
