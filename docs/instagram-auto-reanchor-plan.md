# Instagram contract auto-reanchor — planned activity

Status: **plan only, nothing implemented.** Recorded 2026-12-08.
Goal: when a new Instagram build changes its obfuscated class/field names, re-derive the
working contract automatically (or with minimal human effort), verify it against the real
end goal (a sticker/media message actually arriving in the test DM), publish the result as
JSON, and let SAO fetch and use it at runtime — instead of a manual smali session per build.

## Problem

The 451 implementation resolves methods and constructors by signature (name-independent),
but still hardcodes:

- ~40 obfuscated `X.*` class-name seeds (`X.05bi`, `X.03oB`, `X.0WGV`, `X.04Fd`, `X.09mK`,
  `X.05FD`, `X.01rv`, `X.05RD`, `X.05bj`, `X.0Ar3`, …)
- ~34 obfuscated `A*` field names (`"A00"`, `"A02"`, `"A4k"`, `"A3L"`, `"A4l"`, `"A0F"`, …)

Instagram regenerates both per release. Today every IG update needs a manual smali analysis
session (see `instagram-native-debugging.md`) to refresh these seeds. This plan automates
that refresh.

## Why automation is plausible

Obfuscation changes *names*, not everything else. The following anchors are stable across
builds and can bootstrap discovery:

| Anchor class | Examples | Why stable |
|---|---|---|
| Semantic enum constants | `RIFF_STICKER`, `STATIC_CUTOUT_STICKER`, `ANIMATED_CUTOUT_STICKER`, `ANIMATED_MEDIA` | Appear in GraphQL payloads / server strings |
| GraphQL operation names | `xig_direct_configure_cutout_sticker` | Server contract, not obfuscated |
| Failure constants | `webp_encode_failed`, `file_not_found`, `upload_timeout`, `upload_failed`, `configure_as_sticker_failed` | Server error strings |
| Non-obfuscated packages | `com.instagram.pendingmedia.service.impl.PendingMediaManager`, `com.instagram.model.direct.DirectThreadKey`, `ShareType`, `IGDirectParams`, `com.instagram.common.session.UserSession` | Not in the obfuscator's namespace |
| Structural signatures | 23-param cutout constructor (exact param-type array), `AtomicReference` field, `(enum, boolean)` command shape | Signature layer already relies on these |
| Constructor bytecode | `iput-object p5 → <field>` inside the 23-arg ctor maps parameter position → field name | Argument order is more stable than names |
| Cross-references | Who constructs/reads the `RIFF_STICKER` enum, who implements the handler callback | Call graph survives renaming |

The end goal itself — "a sticker message appears in the test DM thread" — is a clean
pass/fail oracle, and intermediate failure points (error codes like 1675030, native
completion callback errors, absent message rows) localize *which* part of the candidate is
wrong. That enables per-slot retry instead of blind guessing.

## Discovery techniques (static, fully automatable)

Given a decompiled APK (apktool smali), in order:

1. **Anchor search.** Grep smali for stable strings: enum constant names → owning enum
   class (e.g. `X.01rv`); GQL mutation name → configure service classes (`X.0nsD`/`X.0dcV`);
   failure constants → error type (`X.0GMu`).
2. **Reference tracing.** From each anchored class, find referencing classes: constructors
   of the command type, the handler that receives it, the queue that dispatches it, the
   pending-media type. Emit candidate class sets.
3. **Constructor field decoding.** Parse the 23-param constructor body; each
   `mov-object pN, pM` + `iput-object vX, pK` pair yields parameter position → field name
   (`p5 → A0C`, `p16 → A0F`, `p22 → A0L`, …). This recovers the cutout-media field map
   without knowing any name in advance.
4. **Type-uniqueness resolution.** Fields whose type is unique within the class
   (`AtomicReference`, `DirectThreadKey`, the `X.01rv` enum, the cutout-media type) are
   identified by type alone; ambiguous ones (`String`, `boolean`, `Long`) fall back to
   constructor mapping or call-site tracing (e.g. the handler `getAndSet`s the event
   reference — that call site identifies it).
5. **Cross-build consistency.** Compare candidates across several recent APKs; names/roles
   that recur raise confidence; one-off candidates are flagged for human review.

Output: a candidate **shapes JSON** with per-slot confidence scores (see schema below).

## Verification oracle (dynamic, semi-automatable)

The "try one and compare" loop. Failure ladder, deepest point wins:

```
contract load → dispatch accepted → upload completed → configure accepted (GQL 200) → message row present in direct.db
```

1. Build the SAO extension with the candidate JSON injected (shapes loaded from file/remote
   instead of hardcoded SHAPES).
2. Install on the rooted emulator (`emulator-5554`, never a personal phone), launch
   Instagram, navigate to the fixed test DM (24k), trigger sticker paste.
3. Score the attempt:
   - **Message present** (query pulled `direct.db` copy, or scrcpy screenshot) → SUCCESS.
   - **Configure GQL error** (e.g. 1675030) → cutout/media slot wrong; retry alternatives.
   - **Upload failed/timeout** → upload slot wrong.
   - **Dispatch rejected / contract load failed** → class seed wrong.
   - **Server policy error unrelated to shape** (e.g. spam/abuse block) → not a name
     problem; do not retry blindly. Distinguishing these is essential so the oracle does
     not chase phantom regressions.
4. Per-slot retry: swap the failing slot's candidate, keep the rest, re-run. Bound the
   search (e.g. max N attempts per build) and log every outcome as training data.

Constraint: this stage needs a prepared rooted AVD with Instagram logged in and the test DM
set up. Instagram session expiry, 2FA and account-safety rules make unattended CI execution
inadvisable; keep it human-triggered on the local emulator.

## Distribution (trivial — existing pattern)

SAO-extensions already ships a `repo` branch with `index.json` fetched from
`raw.githubusercontent.com` (see `extension-catalog.md`). Reuse it:

- Add `instagram-shapes/index.json` + per-build files, e.g.
  `instagram-shapes/451.0.0.53.80-385713082.json`.
- SAO reads the installed Instagram `versionName`/`versionCode` via PackageManager (already
  done in `SaoXposedModule`), fetches the matching shapes file, **strictly validates** it
  (the contract constructor's existing type/static/instance checks are the validator), and
  uses it in place of the bundled SHAPES.
- Fallback: bundled SHAPES remain the last-verified offline default; mismatch degrades
  gracefully (already implemented in `InstagramComposerPolicy`).
- Security: remote JSON drives reflection. Validate every field against the same signature
  rules the code already enforces; consider checksum pinning or signing like the APK
  catalog does. Never accept a shapes file that changes method *signatures* — only names.

### Shapes JSON sketch

```json
{
  "schema": 1,
  "ig": { "versionName": "451.0.0.53.80", "versionCode": 385713082 },
  "host":     { "owner": "X.01SB", "session": "A0v", "listener": "X.01ZC" },
  "pending":  { "type": "X.03oB", "mediaEnum": "X.06uA", "mediaField": "A10", "shareField": "A1r",
                 "path": "A4k", "dimensions": "A0Z", "aspect": "A0X", "direct": "A72",
                 "modern": "A6M", "legacy": "A6I", "key": "A4l", "attachment": "A3L",
                 "success": "A1O", "uploadStart": "A0B", "mime": "A4o" },
  "command":  { "type": "X.05bi", "metadata": "X.04Fd", "request": "X.0Aqe", "context": "X.0PTm",
                 "contextFactory": "X.0POi", "content": "X.04Fd", "extra": "X.0MM0",
                 "options": "X.0OxW", "queue": "X.04vr", "queueFactory": "X.04vs",
                 "base": "X.0Ar3", "cutout": "X.0WGV", "details": "X.09mK",
                 "mediaId": "X.05FD", "eventEnum": "X.01rv", "sourceEnum": "X.05RD",
                 "handler": "X.05bj", "callback": "X.0Vai" },
  "commandFields": { "X.05bi": { "request": "A02", "clientContext": "A05", "content": "A00",
                   "threadKey": "A02", "cutoutMedia": "A01", "eventType": "A03",
                   "eventReference": "A04", "animatedFlag": "A05" } },
  "cutoutParams": { "constructor": 23, "mapping": { "0": "A00", "4": "A0C", "6": "A0E",
                   "8": "A08", "15": "A0F", "18": "A0K", "19": "A0I", "20": "A0J",
                   "21": "A0L", "22": "A0M" } },
  "confidence": { "command.type": "high", "pending.attachment": "medium" },
  "verification": { "result": "message-present", "device": "emulator-5554",
                    "testedAt": "2026-12-08", "attempts": 1 }
}
```

## Pipeline

- **Stage A — static reanchor (fully automatable).** Fetch new IG APK → apktool → anchors →
  reference tracing → constructor decoding → candidate JSON with confidence. Can run on a
  schedule (cron / GH workflow) against newly published APKs; no account needed.
- **Stage B — device verification (human-triggered, local).** Inject candidate → build →
  install on `emulator-5554` → scripted UI flow (scrcpy) → oracle scoring → per-slot retry.
  Only 24k DM; never a personal device.
- **Stage C — publish.** On success, commit the verified JSON to SAO-extensions `repo`
  branch (index + per-build file). Failed attempts may be archived with their failure
  stage as training data.
- **Stage D — runtime fetch.** SAO queries the repo for the installed IG version, validates,
  applies, falls back to bundled. Optional telemetry reports which builds resolve.

## Phased plan

1. **Phase 1 — static anchor script (the keystone).** Python/bash + apktool. Acceptance
   test: run it against the 451 APK (`/tmp/opencode/ig447.apk`, smali in
   `/tmp/opencode/ig451-smali/`) and require it to independently reproduce today's known
   correct 451 mappings. Ground truth exists, so this is objectively testable. Start here.
2. **Phase 2 — remote shapes loading (app side).** Make SAO stop depending on compiled-in
   `SHAPES`: read the installed Instagram `versionName`/`versionCode` via PackageManager
   (already done in `SaoXposedModule`), fetch the matching shapes JSON from the
   SAO-extensions repo, validate it strictly — the contract constructor's existing
   type/static/instance checks are the validator — and use it in place of the bundled
   seeds. Bundled SHAPES remain the offline fallback; a mismatch degrades gracefully
   (already implemented in `InstagramComposerPolicy`). This is what lets the app actually
   *consume* remotely-derived mappings instead of hardcoded ones.
3. **Phase 3 — device oracle harness (the "try and compare" loop).** Inject a candidate
   shapes JSON → build → install on `emulator-5554` → scripted paste into the 24k DM
   (scrcpy-driven) → score the attempt against the failure ladder (contract load →
   dispatch accepted → upload completed → configure accepted → message row present in
   `direct.db`). The deepest failure point identifies which slot is wrong, so the harness
   retries alternatives *per-slot* rather than guessing blindly, bounded per build.
   Server-policy errors (e.g. spam/abuse blocks) are classified separately so the loop
   never retries name candidates against a policy wall. Human-triggered: it needs the
   rooted emulator and a logged-in IG account, so unattended CI is inadvisable.
4. **Phase 4 — publish + automation.** On verified success, commit the shapes JSON to the
   SAO-extensions `repo` branch (index + per-build file); archive failed attempts with
   their failure stage as training data. Then schedule Phase 1's static script (cron / GH
   workflow) against newly published Instagram APKs so a new IG build automatically gets
   candidate mappings generated. Manual smali sessions shrink to "review the flagged
   low-confidence slots" only.

## Open questions / risks

- Constructor **argument order** stability is assumed by the positional field decoding; if
  Instagram reorders params, that decoder breaks and we fall back to name matching.
- Fields not written by any constructor (e.g. the event `AtomicReference`) need type
  uniqueness or call-site tracing; some may resist full automation.
- Server-side policy changes can block delivery regardless of correct names; the oracle
  must classify error codes so it does not retry name candidates against a policy block.
- Obfuscator changes can alter class *structure* (new wrapper classes, split handlers), not
  just names; reference tracing may need updating too.
- IG account/session health on the verification emulator is a maintenance cost; keep the
  test account disposable and the flow minimal (one message, no scrolling/spam).
- Remote JSON is a reflection-driving input: treat it as untrusted data, validate hard,
  consider pinning/signing before it leaves the lab.

## Related

- `docs/instagram-native-debugging.md` — the manual process this plan replaces.
- `docs/extension-catalog.md` — the remote-JSON distribution pattern to reuse.
- Code: `InstagramAnimatedContract.SHAPES` (current seeds), `InstagramStickerCommand`
  (cutout param positions), `InstagramStickerDispatch` (handler/callback slots),
  `SaoXposedModule` (version read + hook installation).