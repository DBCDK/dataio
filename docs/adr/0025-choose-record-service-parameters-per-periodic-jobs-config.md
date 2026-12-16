# 25. Choose record-service parameters per periodic jobs config

Date: 2026-12-16

## Status

Accepted

Implemented under DI-3280.

## Context

The periodic jobs harvesters (`harvester/periodic-jobs` and `harvester/periodic-jobs-rr-v3`) fetch each
harvested record from record-service, the rawrepo v2 record-service and the rawrepo v3 record-service
respectively. Both services expose the same collection endpoint, with the same parameters and meaning, and
every parameter defaults to `false`. The harvesters send two sets of parameters:

| param             | default                          | without expansion                |
|-------------------|----------------------------------|----------------------------------|
| expand            | true                             | false                            |
| excludeAutRecords | true                             | false                            |
| allowDeleted      | true                             | true                             |
| useParentAgency   | true for 191919, otherwise false | true for 191919, otherwise false |

`useParentAgency=true` makes record-service merge a DBC enrichment (191919) onto the common record (870970)
with fields 001, 010, 020, 990, 991 and 996 kept from the common record, so the result carries
`001 *b 870970`.

An expanded record has its authority links replaced by the authority data. Field 100 with
`*5 870979 *6 19386929` comes back as `*a Poulsen *h Per`. That is right for a job that delivers records
to readers, and wrong for a job that writes the record back to rawrepo, because the link is then lost.
The "Remove OVE codes" harvest (`STANDARD_WITH_HOLDINGS` with holdings filter `WITHOUT_OVE`) writes back
to rawrepo and lost its authority links this way.

Configs are edited in an external GUI (dataio-frontend-v2) that cannot set a new config field until it is
changed. The GUI and the flow-store keep fields in `content` they do not recognise. The harvester does not:
after each run it writes the config back with the new `timeOfLastHarvest`, serialised from `Content`, and
drops any field `Content` does not declare.

## Decision

The base `RecordFetcher` in each harvester builds the record-service request in three layers:

1. The default from the table above, the same in both harvesters.
2. Replaced by `RecordServiceParams.WITHOUT_EXPANSION` when
   `PeriodicJobsHarvesterConfig.Content.derivedRecordServiceParams()` returns it, which it does for
   harvester type `STANDARD_WITHOUT_EXPANSION` or `HAS_COVER_PAGE`, and for `STANDARD_WITH_HOLDINGS`
   with holdings filter `WITHOUT_OVE`. The holdings filter only counts for the type that applies it, since
   the GUI leaves old filters on configs of other types.
3. Each value set in the config's optional `recordServiceParams` field replaces that one parameter.

Layer 2 derives the parameters from fields every config already has. It fixes the OVE harvest without a
config edit, and keeps the `STANDARD_WITHOUT_EXPANSION` and `HAS_COVER_PAGE` configs fetching as they do.

Layer 3 works per value. A config of type `STANDARD_WITHOUT_EXPANSION` with
`"recordServiceParams": {"allowDeleted": false}` still fetches without expansion, and only stops including
deleted records. A value the config does not set keeps what layers 1 and 2 give, so changing one value
never changes another. The flip side is that a config cannot stop the harvester from sending a parameter
it sends by default, only change its value.

`RecordServiceParams` is a value class with one nullable component per parameter. A `null` component is not
stored. In `WITHOUT_EXPANSION` `useParentAgency` is `null`, so it keeps the agency-based value from layer 1.

Every harvest operation that fetches through the base `RecordFetcher` follows these layers.
`STANDARD_WITHOUT_EXPANSION` runs the plain `HarvestOperation`, and `HasCoverHarvestOperation` extends
`HarvestOperation` directly.

No config row changes. A config without the field is read with `recordServiceParams` set to `null`, and
written back without it, because `Content` leaves out properties without a value. Only an explicit edit,
through the GUI or the flow-store API, adds the field.

The harvesters are the only components that write periodic jobs configs back. Once they run this change, a
GUI that sets the field can be deployed at any time, with no coordination between the deploys.

## Planned next step

Layer 2 goes away, so that a config states how records are fetched and the harvester type only
decides which records are harvested:

1. Teach the GUI the `recordServiceParams` field.
2. Set `recordServiceParams` to `{"expand": false, "excludeAutRecords": false, "allowDeleted": true}` on
   every config layer 2 matches: the `STANDARD_WITHOUT_EXPANSION` configs, the `HAS_COVER_PAGE` configs and
   the `WITHOUT_OVE` configs. All three values are set, because without layer 2 the base is the harvester's
   default. A value the config already sets is kept.
3. Change the `STANDARD_WITHOUT_EXPANSION` configs to `STANDARD`.
4. Remove layer 2 and `derivedRecordServiceParams`. A config then gets the harvester default with its own
   values on top.
5. Remove `STANDARD_WITHOUT_EXPANSION` from `HarvesterType`.

Step 5 comes last. A stored config that still holds `"harvesterType": "STANDARD_WITHOUT_EXPANSION"` fails
to deserialise once the value is gone, so every row is checked first, disabled ones included.

`HAS_COVER_PAGE` and `STANDARD_WITH_HOLDINGS` stay, because they select records: one drops records that
already have a cover, the other filters on holdings.

## Alternatives

**Only the config field, with no layer 2.** The OVE config and the `STANDARD_WITHOUT_EXPANSION` and
`HAS_COVER_PAGE` configs would need the field set before the harvesters are deployed, and the GUI cannot
set it yet. Layer 2 needs no config edit and is removed once the configs set the field.

**The field replaces all parameters when set.** A config would get exactly the values in the field, and a
value it leaves out would not be sent. Setting one value in the GUI would then silently drop the others the
config fetches with today, for example `expand=false` on a `STANDARD_WITHOUT_EXPANSION` config.

**Another specialised harvest operation for the OVE harvest.** It would repeat what
`RecordsWithoutExpansionHarvestOperation` did, and each new combination of record selection and fetch
parameters would need another class.

**A named fetch mode such as `EXPANDED` or `WITHOUT_EXPANSION`.** It is harder to misconfigure, but it
is the same idea as `STANDARD_WITHOUT_EXPANSION` under a new name, and a new need means a new enum value
and a code change. A value class maps one to one onto record-service parameters.

**Sending `keepAutFields=true` with the expanded request.** It still asks for an expanded record and adds
a parameter combination no harvest uses. The without-expansion parameters are already in use for the
`STANDARD_WITHOUT_EXPANSION` configs.

## Consequences

The OVE harvest fetches records unexpanded once the harvesters are deployed, with no config change.
Every other periodic-jobs config fetches with the same parameters as before. A config can be given other
parameters through the field without a code change.

The periodic-jobs-rr-v3 harvester sends the full default from the table, where it sent only `expand=true`
and left the rest to record-service's `false` defaults. A config moved from periodic-jobs to
periodic-jobs-rr-v3 now fetches the same records. The 8 v3 configs in production are disabled. When one is
enabled, DBC records arrive with `001 *b 870970`, deleted records are harvested, and authority records are
left out of the collection.

The fetch parameters depend on the holdings filter for now. This coupling ends with the planned next step.

In the v3 harvester a `STANDARD_WITHOUT_EXPANSION` record that record-service does not return gets the
base fetcher's diagnostic text ("Empty record collection returned for ..."). It is a FATAL diagnostic on
the item as before.
