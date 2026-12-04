create or replace view merlin.analysis_activity as
(
  select 'revision'::text as source_kind,
         a.revision_id as source_ref,
         a.id::bigint as activity_id,
         a.type,
         a.name,
         a.category,
         a.start_time,
         -- No end when the source gave none that can be used: an unknown end, or one before the start (the
         -- activity is stored at its start only so it can be drawn), as the UI's activity details read them.
         case when a.metadata ? 'endUnknown' or a.metadata ? 'endInvalid'
                or jsonb_typeof(a.metadata -> 'endTime') = 'string'
              then null else a.end_time end
    from merlin.source_activity a
  union all
  select 'simulation'::text,
         sd.id,
         span.span_id::bigint,
         span.type,
         coalesce(directive.name, span.type),
         null::text,
         sd.simulation_start_time + span.start_offset,
         sd.simulation_start_time + span.start_offset + coalesce(span.duration, interval '0')
    from merlin.simulation_dataset sd
    join merlin.span span on span.dataset_id = sd.dataset_id
    join merlin.simulation sim on sim.id = sd.simulation_id
    left join merlin.activity_directive directive
      on directive.plan_id = sim.plan_id and directive.id = (span.attributes#>>'{directiveId}')::integer
  union all
  -- A plan's current directives. Their start is the anchor-resolved approximate start; a directive has no end.
  -- ponytail: get_approximate_start_time walks anchors per row; fine for plans of a few thousand directives,
  -- a materialized start per directive if sorting large plans gets slow.
  select 'plan'::text,
         ad.plan_id,
         ad.id::bigint,
         ad.type,
         coalesce(nullif(ad.name, ''), ad.type),
         null::text,
         merlin.get_approximate_start_time(ad.id, ad.plan_id),
         null::timestamptz
    from merlin.activity_directive ad
  union all
  -- The external events of the derivation groups linked to a plan, as derived: records of the plan's source in an
  -- analysis, as on its timeline. Category is the derivation group.
  select 'plan'::text,
         pdg.plan_id,
         merlin.analysis_external_event_id(de.derivation_group_name, de.source_key, de.event_type_name, de.event_key),
         de.event_type_name,
         de.event_key,
         de.derivation_group_name,
         de.start_time,
         de.start_time + de.duration
    from merlin.plan_derivation_group pdg
    join merlin.derived_events de on de.derivation_group_name = pdg.derivation_group_name
);

call migrations.mark_migration_applied(47);
