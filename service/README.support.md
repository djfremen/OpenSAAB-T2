# Support API deployment source

`OpenSAAB-T2/service/support_reports_api.py` is the deployment source of truth. The canonical OpenSAAB product repository keeps a generated mirror in `service/support/`; run `sync_canonical_support.py` to update it and `--check` to detect drift. Its manifest pins the source commit and file hashes. Make API changes here, then regenerate the mirror. The mirror's test imports are adjusted for its nested Python package; the API module is byte-identical.

## Build without rolling back the live service

Inspect the active Koyeb deployment and use its exact `repository@sha256:...` image digest as `OPENSAAB_SUPPORT_BASE_IMAGE`. The Dockerfile deliberately has no default base. It replaces only `/app/support_reports_api.py` and inherits the base command, environment, security API, password handling, collector and website.

The October 16 live image starts `collector_entrypoint:app`; it has no `server` module. The old September 15 base and `support_entrypoint.py` command therefore do not describe the current deployment. That helper remains historical source and is not copied or selected by the Dockerfile. Do not restore its CMD or build a service update from the old mutable base tag.

From a clean reviewed checkout:

```sh
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s service/tests -p 'test_*.py'
python3 service/sync_canonical_support.py --canonical-root /path/to/OpenSAAB
python3 service/sync_canonical_support.py --canonical-root /path/to/OpenSAAB --check
```

Build with `docker build --platform linux/amd64 --file service/Dockerfile.support --build-arg OPENSAAB_SUPPORT_BASE_IMAGE=EXACT_LIVE_DIGEST --build-arg OPENSAAB_SUPPORT_VERSION=DISTINCT_SERVER_VERSION --build-arg OPENSAAB_SUPPORT_SOURCE_REVISION=FULL_COMMIT --tag DISTINCT_IMAGE_TAG service`. The uppercase values are placeholders. Retain the resulting image digest and compare its inherited application files/command with the baseline before deployment. Do not copy production credentials into source, build arguments, image layers or logs.

## Report compatibility and privacy

Format 1 retains canonical receipt bytes. The known `normal_stop` reason is accepted for older iOS clients; arbitrary reason text is still rejected. Format 2 requires preparer and session-launch identities; the core may never have started. Panic locations and all three offline profiles remain accepted. Identity metadata goes to derived `support-index/v1/` and `support-submissions/v1/` objects; original reports stay under `support-reports/v1/`. A failed sidecar write does not reject a confirmed report. Old reports are not automatically backfilled by deploying this module.

Claims match a trusted release manifest only when its recorded hashes/version/revision agree. This is a metadata comparison, not remote attestation that a client actually ran those bytes. No trusted manifest is generated or published by this patch. Without one, claims remain explicitly unverified.

The operations brief excludes logs, stacks, descriptions and panic locations. The private fingerprint triage job must accept both stored report formats before format-2 clients ship; older `0.1.0-cloud.3` code rejected format 2. Its `0.1.0-cloud.4` compatibility update preserves grouping and keeps identity containers out of model prompts. Its recurring execution remains a separate deployment/capacity decision.

Keep admin routes private and authenticated; do not open the production admin surface to run backfill. Verify .92-shaped format-1/2 uploads, old receipt stability, iOS/desktop acceptance, malformed identity/panic rejection, service health and unchanged public website/security behavior before declaring a rollout complete. Retain synthetic test receipts separately from user incidents.


## Intake reliability candidate 0.2.30-support.2 (source only)

Invalid payloads remain HTTP 400. A bounded per-process minute counter is stored
at `metrics/support-rejections/v1/YYYY-MM-DD/HHMM/<instance>.json` in the private
support bucket. Rows contain a fixed rejection code, status, constrained claimed
platform/version and count. No rejected body, hash, address, header, field name
or exception text is stored. Unknown claims stay `unknown`; at most 68 groups
are retained per minute. Storage failure preserves the HTTP response and emits
only a fixed safe fallback event. Existing admission limits also bound rejected
requests; rate-limited requests and failures before the request reaches intake
are outside these counters.

Run deploy smoke probes through `POST /api/admin/support/probes` with the existing
administrator bearer credential and the normal reviewed-report consent header.
It uses the same parser and confirmed-write verification as reports but writes
only `support-probes/v1/`; it creates no incident/index/submission sidecars and
has separate admission limits. A public `X-OpenSAAB-Probe` header changes nothing.
Historical report objects remain immutable; do not move past synthetic reports.

The watchdog source candidate reads these minute counters and alerts on at least
three `invalid_report` rejections in 15 minutes. Deploying either source alone
does not establish end-to-end telemetry. Validate both exact deployments before
claiming live monitoring coverage. No deployment is performed by these tests.

The canonical shared contract and generated-client gate are
`OpenSAAB/emulator/ui/support-report-schema.json` and
`OpenSAAB/scripts/support/check_contract.py`. It executes actual Android Java
serializers with host-only OS fixtures and the shared Rust collector, then
checks schema, intake parser and a confirmed in-memory storage round-trip.
Native iOS dispatch has an additional host test. Host tests do not qualify
installed applications, native libraries, adapters or vehicle workflows.

## Private MP4 video attachments (support-videos/v1/)

Consented in-app MP4 screen recordings can be attached to an already-submitted
support report via `POST /api/support/reports/{report_id}/video` with headers
`X-OpenSAAB-Consent: support-video-v1` and `Content-Type: video/mp4`.

- **Limits:** 25 MiB maximum per clip, valid MP4 `ftyp` header required, max 1
  clip per `report_id` (same-SHA-256 retry is idempotent; different clip returns
  `409`), 24-hour attachment window from report upload (`410` afterward), and a
  separate rate limit (3/hour per IP, 30/hour total).
- **Streaming:** Incoming bytes stream through a 256 KiB `SpooledTemporaryFile`
  directly to private R2 storage under `support-videos/v1/<report_id>/<sha16>.mp4`
  with metadata sidecars under `support-videos-index/v1/<report_id>.json`.
- **Admin access:** Authenticated administrators retrieve metadata at
  `GET /api/admin/support/reports/{report_id}/video` and stream the MP4 from
  `GET /api/admin/support/reports/{report_id}/video/download`. No public GET
  route exists.
- **30-day default & opt-in regression archive:** By default (or when
  `X-OpenSAAB-Retention: 30-days` is sent), clips are stored under
  `support-videos/v1/<report_id>/<sha16>.mp4` (`retention_days: 30`,
  `archive_opt_in: false`) and covered by the 30-day R2 bucket lifecycle rule.
  When a tester explicitly opts in (`X-OpenSAAB-Retention: archive-opt-in`),
  the clip is stored under the separate `support-videos-archive/v1/<report_id>/<sha16>.mp4`
  prefix (`retention_days: 0`, `retention_policy: "archive_opt_in"`,
  `archive_opt_in: true`), exempt from the 30-day auto-expiry rule and eligible
  for private local regression mirroring (deletion requests still apply).
