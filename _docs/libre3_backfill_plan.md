# Libre 3: fetch missed readings after a reconnect (backfill) - plan

Status (2026-12-06):

- Step 1 (embedded 5 minute value, no write) runs on the phone since 2026-12-03 and has filled gaps.
- Christian allowed the narrow exception for steps 2-4 (two backfill requests on the control
  channel, nothing else). Steps 2-4 are written (`plugins/libre3/.../backfill/`), not yet confirmed
  on a real sensor. See "As built" below.

## Why

The driver only takes the reading the sensor sends live, once a minute. Readings from a time
without a link are lost for good. Seen on the iPhone on 2026-12-02:

- one minute lost on every app restart;
- about 11 minutes lost while the phone was in a pocket (the reconnect problem that was fixed in
  `Libre3GattClientIos` the same day made it worse, but any real outage loses data).

The sensor keeps its readings. The Abbott app fills gaps by itself when the phone comes back in
range. The shared driver (`commonMain`) has no code for this, so Android has the same gap.

## Sources

| Project | Licence | Pin | Used for |
|---|---|---|---|
| LibreLoop | MIT | `57853f3` | when and how to ask, sensor quirks, de-duplication |
| RoundWhiteDiscKit | MIT | `e66da6c` | `PatchControlCommand` byte layout, test vectors, page decoder |
| Juggluco | GPL-3 | current `master` | cross-check of the byte layout only. No code is copied. |

LibreLoop is already an upstream of this module (see `plugins/libre3/NOTICE`).
RoundWhiteDiscKit is new: if we port from it, it needs a NOTICE entry with its MIT text.

## Protocol facts (two independent sources agree)

- **Request**: 7 plain bytes, written to `PATCH_CONTROL`, encrypted with the session key as packet
  kind `KIND_0` (RoundWhiteDiscKit: `patchControlWrite = .kind0`).
  - `01 00 01 <lifeCount, 4 bytes little endian>` - historical stream (one value per 5 minutes)
  - `01 01 01 <lifeCount, 4 bytes little endian>` - clinical stream (one value per minute)
  - Test vectors: historical from 5 = `01000105000000`, clinical from 1 = `01010101000000`,
    historical from 907 = `0100018b030000`.
  - The sensor sends everything with `lifeCount >= from`, then stops. There is no end marker.
- **Answers**:
  - historical pages on `HISTORIC_DATA`: start lifeCount (2 bytes), then 2-byte values, each 5
    lifeCounts apart;
  - clinical records on `CLINICAL_DATA`: 14 bytes - lifeCount (2), raw (8), reading mg/dL (2),
    historic mg/dL (2).
- **Free history in every live reading**: each live packet also carries one 5-minute historical
  value, for a lifeCount about 17 to 19 minutes back. Our parser reads the live value only and
  drops this one.

## Sensor quirks (from LibreLoop field notes)

- The notify for `HISTORIC_DATA` / `CLINICAL_DATA` must be on, or the pages never arrive.
- Never ask from lifeCount 0: the sensor ignores it. Ask from (last stored - 10), or at most 180
  lifeCounts back.
- The sensor writes a 5-minute value about 17 minutes late. LibreLoop asks a second time 22
  minutes after the reconnect to get that tail.
- A second command while pages still arrive is refused (ATT error). Wait until no page came for
  1.5 seconds (at most 15 seconds) before the clinical request.
- Clinical only for the last 30 minutes, so a long outage does not flood AAPS with 1-minute values.

## Safety decision (decided: allowed, only the two requests)

`Libre3DisconnectPolicy` says the driver never writes to the control channel, for any reason. The
reason is real: the same channel takes `05 00 00 00 00 00 00`, which ends the sensor for good.

Steps 2-4 below need two writes to that channel. The proposal:

- a closed type with exactly two members (historical, clinical) that builds the 7 bytes; no other
  plain text can be built, and the bytes are checked (first byte `01`, second `00` or `01`) right
  before encryption;
- a test that tries all inputs and asserts the first byte is always `01`;
- `mayWriteSensorCommand` for a session end stays `false`;
- `Libre3GattClient` gets one narrow method for this, not a general control write.

Step 1 needs no write at all.

## Steps

1. **Embedded history (no write).** Read the 5-minute value from each live packet. Insert it only
   when AAPS has no reading for that lifeCount. Closes gaps with about 20 minutes delay, at 5-minute
   steps. Low risk; worth doing even if the rest waits.
2. **Historical request** once per session, after `session up` and the first live reading. From
   (last stored lifeCount - 10), bounded to 180 back. Parse the pages and insert missing lifeCounts.
3. **Clinical request** for the last 30 minutes, after the historical pages stopped.
4. **Second historical request** 22 minutes later, for the tail.

## Data rules

- Time = activation time + lifeCount x 60 s. This is the same rule as the live path and as
  LibreLoop (`activatedAt + lifeCount * 60`).
- One reading per lifeCount. A live reading is never replaced by a backfilled one.
- Backfilled readings go through the same usable check as live ones (warm-up, expiry, valid range),
  have no trend arrow, and are logged with their source.
- AAPS takes old readings in the past without dosing on them; only the newest reading drives the
  loop. A gap that is filled late changes graphs and statistics, not a past decision.

## Tests

- Command bytes against the three vectors above.
- Page and clinical parsers against captured frames (to collect with `LIBRE3_TRACE` on a real sensor).
- De-duplication: live wins, the same lifeCount twice gives one row.
- The guard test for the command type.
- On the phone: AAPS closed for 10 minutes, then opened; the gap must close.

## As built (steps 2-4, 2026-12-06)

- `Libre3BackfillCommand`: private constructor, only `historical(from)` and `clinical(from)`.
  `checkedPlaintext()` checks the 7 bytes again; `isBackfillRequest` is checked once more in
  `Libre3BleSession.sendBackfillRequest` right before encryption. Lifecount is 2 bytes plus two zero
  bytes, as in RoundWhiteDiscKit (same bytes as "4 bytes little endian" for every real lifecount).
- Write frame: 7 bytes sealed with the session key, kind `KIND_0`, outbound number counting from 1
  per session, then the number as 2 bytes (13 bytes). Same as LibreLoop `issueBackfill`.
- `Libre3GattClient.writeBackfillRequest` is the only way to `PATCH_CONTROL`. `write` and
  `writeRaw` refuse that channel (`refuseControlChannel`).
- `Libre3BackfillPlanner` (pure, tested): after the first usable live reading of a session.
  - No gap (last stored lifecount = live - 1): nothing is sent.
  - Historical from (last stored - 10), at most 180 back, never 0. Left out when the gap is newer
    than 17 minutes (the sensor has no 5 minute value for it yet).
  - Clinical for the last 30 minutes after 1.5 s without a page (at most 15 s). 3 tries, 2 s and
    4 s apart. All 1 minute values are kept (the live stream is 1 minute too).
  - Tail request 22 minutes after the first live reading, **only when a 5 minute slot of the gap is
    still empty**. Usually step 1 has filled the tail by then, so no write is made.
  - At most 3 failed requests per session, then nothing until the next session.
  - Only the production slot. A pre-soak sensor is never asked.
- The read loop handles `HISTORIC_DATA` and `CLINICAL_DATA`. Values go through
  `Libre3BackfillValue.toSampleOrNull` (start time known, shown range, warm-up and end, older than
  the newest live reading) and then the same `onHistoricalGlucose` path as step 1.
- The plugin now asks the database before it inserts a stored value: any reading within 30 s means
  no insert, so a live reading is never overwritten.
- Log marker `LIBRE3_BACKFILL`: plan start, every request (`written=true/false`), every page, plan end.
