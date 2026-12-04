# Generic CSV and JSON sources

Two adapters read ordinary data files with no mission model and no custom adapter. Each file becomes a
normal Source and SourceRevision.

| Adapter id | Reads | Produces |
| --- | --- | --- |
| `generic_csv` | CSV, or TSV when the header has tabs and no commas | activities **or** resources |
| `generic_json` | PlanDev's generic JSON object, or RAVEN's generic JSON array | activities **and/or** resources |

Example files are in [`examples/`](examples/). All of them are SYNTHETIC: a fictional mission with invented
values. The UI serves the same files from `/examples/sources/`.

## Times and durations

**Times** are UTC and can be written as:

- ISO-8601: `2031-01-01T10:00:00Z`, or with an offset, e.g. `+02:00`. With no zone it is read as UTC. A space may
  replace the `T`.
- Day of year: `2031-001T10:00:00[.ffffff]`, also `2031-001/10:00:00`. A trailing `Z` or ` UTC` is allowed.

Precision is microseconds; finer digits are truncated.

**Durations** are non-negative and can be written as:

- ISO-8601: `PT15M`, `P1DT2H`.
- Clock: `HH:MM:SS[.fff]`, where hours may pass 24.
- With days: `DDDTHH:MM:SS` or `D:HH:MM:SS`.
- A plain number of seconds.

In a CSV whose duration header contains `(min)`, e.g. RAVEN's `Duration (Min)`, a plain number counts minutes.

## CSV

The adapter uses an RFC 4180 parser:

- Quoted fields can hold commas, `""`, and line breaks.
- Lines can end in CRLF or LF.
- The text must be UTF-8. A leading BOM is ignored.
- Blank lines are skipped.

**The header row is required.** Every row must have as many fields as the header. Header names are matched
ignoring case, and runs of spaces, `_` and `-` count as one space.

**How the table is read:** with a `start` column it is read as activities. Otherwise, with a `time` column, it
is read as resources. The config's `mode` overrides this.

### Activities: one per row

| Role | Recognized headers | |
| --- | --- | --- |
| start | `start`, `start time`, `begin`, `tstart`, `Tstart Assigned` | required |
| end | `end`, `end time`, `stop`, `tend`, `Tend Assigned` | optional |
| duration | `duration`, `duration (s)`, `duration (min)` | optional; `end` wins when both are given |
| type | `type`, `activity type` | type or name required; each defaults to the other |
| name | `name`, `activity name` | |
| id | `id`, `activity id`, `key` | default: `line N`, the row's line |
| category | `category`, `group`, `subsystem` | |
| parameters | `parameters`, `activity parameters` | a JSON object; RAVEN's `;`-for-`,` is accepted |
| attributes | `metadata`, `attributes` | a JSON object |

**Other columns:**

- RAVEN display columns are kept as attributes: `Color`, `Icon`, `legend`, `Draw Type`, `TpreStart Assigned` and
  `TpostEnd Assigned`.
- Every other column is a **parameter**, and blank cells are left out.

**Parameter values are typed conservatively:**

- Plain integers and decimals become numbers.
- `true` and `false` become booleans.
- Everything else stays text. That includes `007`, `+5`, `1,000` and `NaN`, so identifiers keep their leading
  zeros.

**End times:**

- **Point events.** An end equal to the start, or a duration of 0, makes an instantaneous event. So does a table
  with no end or duration column at all.
- **Unknown end.** A blank end and blank duration in a table that has those columns means the end is unknown. The
  activity is drawn at its start with `metadata.endUnknown: true`.
- **Invalid end.** An end before the start is an error. It is never corrected silently.

IDs must be unique within the file. Identical IDs in different revisions are not taken to be the same event.

### Resources: wide or long

**Wide** (the common spreadsheet): a time column, plus one resource per other column.

```csv
time,Battery SOC (%),Power draw (W),spacecraft_mode,transmitter_enabled
2031-01-01T10:00:00Z,95,120,IDLE,false
```

**Long** (RAVEN's arrangement): `time`, `name` (or `resource`), `value`. Each distinct name is one resource:

```csv
Data Timestamp,name,Data Value
2031-001T08:00:00,Solar array current,11.5
```

A time column alone with `Data Value` (RAVEN's default) is one resource, named `Data Value`.

**Types** are inferred from every value in the column:

- All numbers gives `real` or, when every value is integral, `integer`.
- All `true`/`false` gives `boolean`, drawn as states.
- Anything else gives `string`, drawn as states.

A column mixing numbers with text is an error that names both lines. To keep such a column as text, declare it
`string` in the config. A value that contradicts a declared type is an error, including a fractional value
(`1.5`) in a column declared `integer`; integral values such as `2.0` are accepted.

**Units** come from the header, e.g. `Power (W)` or `Power [W]`. The resource is then named `Power`. Units are
never guessed from a name.

**Interpolation:** numeric resources hold their last value (`constant`) unless the config says `linear`. States
always hold.

**Missing data** is never turned into zero:

| Cell | Wide table | Long table |
| --- | --- | --- |
| blank | no sample: the previous value continues | a null value |
| `null` | a valid null: the resource is defined and has no value | same |
| `gap` | the resource is undefined from this time to its next sample | same |
| `NaN`, `inf` (numeric) | stored as null and counted in `progress.nonFiniteAsNull` | same |

**Ordering:** rows may be out of time order, and the importer sorts them. Equal times keep file order.

### Config (`adapter_config`)

All fields are optional. The UI's import preview writes only what you change. The config is stored with the
revision, so the import is reproducible.

```json
{
  "mode": "activities",
  "columns": { "start": "Begin (UTC)", "type": "Kind", "time": "Epoch" },
  "interpolation": "linear",
  "resources": {
    "Battery SOC (%)": { "name": "Battery", "units": "%", "type": "real", "interpolation": "linear", "category": "Power" }
  }
}
```

- `columns` maps a role (`time`, `start`, `end`, `duration`, `type`, `name`, `id`, `category`, `value`) to a header.
- `resources` is keyed by column (wide) or by name (long).

## JSON

### PlanDev's generic JSON

The file is an object with `activities`, `resources` or both, plus an optional `product`. The schema is
[`generic-source.schema.json`](generic-source.schema.json), and the example is
[`examples/synthetic-mission-data.json`](examples/synthetic-mission-data.json).

```json
{
  "product": { "name": "...", "version": "1", "generatedAt": "2030-12-31T18:00:00Z", "mission": {} },
  "activities": [
    { "id": "obs-1", "type": "Imaging", "name": "Europa observation", "start": "2031-01-01T10:00:00Z",
      "end": "2031-01-01T10:15:00Z", "category": "Science", "parameters": { "target": "Europa", "exposure_ms": 120 } }
  ],
  "resources": [
    { "name": "Power", "type": "real", "units": "W", "interpolation": "linear", "category": "Power",
      "samples": [["2031-01-01T10:00:00Z", 120], ["2031-01-01T10:15:00Z", null], { "time": "2031-01-01T10:20:00Z", "gap": true }] }
  ]
}
```

**Activities:**

- `type` (or `name`) and `start` are required.
- `end` or `duration` is optional. A duration is a string, or a number of seconds.
- Leave out both `end` and `duration` for an instantaneous event. Write `"end": null` for an unknown end.
- `parameters` is a JSON object kept with its types.
- Unrecognized fields become attributes.

**Resources:**

- `name` is required, and `key` defaults to `name`. Keys must be unique.
- `type` is `real`, `integer`, `boolean` or `string`. When it is missing, it is inferred from the first value.
- A sample is `[time, value]` or `{"time", "value"}`.
- A `null` value is a valid null, and `{"time", "gap": true}` is a gap.

**The file is rejected** when it has:

- any other top-level field (only `$schema` and `description` are also allowed), or
- neither `activities` nor `resources`.

**Probing:** the adapter claims an object only when its top-level fields are all from this list. seqJSON,
simulation results and other JSON are therefore never mistaken for it.

### RAVEN's generic JSON

The file is an array of flat records with RAVEN's field names. It is read exactly like a CSV with those
headers:

- `Data Timestamp` / `Data Value` (with an optional `name`) for resources.
- `Tstart Assigned`, `Tend Assigned`, `Activity Name`, `Activity Type`, `Activity ID`, `Duration` and
  `Activity Parameters` for activities.

For resources, an explicit `null` value is a null sample, as in RAVEN, while a record that leaves the field
out has no sample for it (the previous value continues). In activity fields a `null` is a blank cell, so
`"Tend Assigned": null` is an unknown end.

The adapter claims an array only when its first record has `Data Timestamp` or `Tstart Assigned`.

## RAVEN compatibility

RAVEN sends generic files to MPS Server unchanged. MPS Server stores each row and applies a field mapping when
the data is read back. The mapping is either the default field names or a separately uploaded mapping file.

**Read directly:**

- Generic CSV/TSV and JSON using the default field names: `Data Timestamp`, `Data Value`, `name`,
  `Tstart Assigned`, `Tend Assigned`, `Activity *`, `Duration` (with `(Min)`), and `Activity Parameters`
  (with `;` for `,`).
- Times in day-of-year (RAVEN's default) and ISO-8601 without a zone (RAVEN's `dom`).

**Differences:**

- **Mapping files are not read.** A file that needs one is imported with this adapter's `columns` and
  `resources` config. In RAVEN, a wide resource file needed a mapping; here it needs none.
- **Other time formats.** Julian dates, `secs`/`days`, and relative times (`CUSTOM` time system) are not
  supported; convert them to UTC.
- **Display fields** such as `Color`, `Icon`, `legend` and `Draw Type` are kept as attributes, not used for
  drawing.
- **Errors fail the import.** RAVEN/MPS skipped malformed rows and rows without a start. Here they fail the
  import with the row named (up to ten problems listed).
