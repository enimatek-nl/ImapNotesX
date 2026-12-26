# F-Droid tester findings 2026-12-25 — fix plan

**Status 2026-12-26: all six points are implemented and verified on a Pixel 3a (Android 12) against
`scripts/mock_imap_server.py` — see [Verification results](#verification-results-2026-12-26-pixel-3a)
at the end. Two follow-ups stay open: a positive STARTTLS test needs a server that offers STARTTLS,
and the `SSL/TLS (accept all certificates)` question in slice 1b.**

Source: <https://gitlab.com/fdroid/fdroiddata/-/merge_requests/54493>, note by `fearmikey`
(2026-12-25 20:00 UTC), testing the reproducible APK of `v1.5-03` (10502, `442b2b05`) against a
local GreenMail IMAP server plus a source read.

Every finding below was re-verified in the source at `main` (`9499962`); the line numbers are the
current ones.

## Summary of the review

| # | Finding | Severity | Verified where |
|---|---------|----------|----------------|
| 1 | STARTTLS silently falls back to plaintext (`LOGIN` in clear) | **must fix — security** | `Sync/SyncUtils.java:307-318` |
| 2 | Restore from archive / multi-mail share imports only the **first** note | **must fix — data loss** | `Miscs/UpdateThread.java:210-262` |
| 3 | Non-ASCII / accented titles garbled after sync (`=?UTF-8?` vs `contains("=?utf")`) | **must fix** | `Sync/SyncUtils.java:441-451` |
| 4 | Deleting a note does not trigger a sync (stays on server up to 6 h) | optional | `Miscs/UpdateThread.java:276` |
| 5 | `Internet` is too broad a category | optional (metadata) | `fdroid/nl.enimatek.imapnotesx.yml:3` |
| 6 | Dark mode: text on a yellow note row is hard to read | optional (UI) | `NotesListAdapter.java:493,531-538` + `values-night/colors-night.xml` |

Tester explicitly confirms as working: SSL/TLS with a valid cert (untrusted refused), create/edit,
offline note uploaded on reconnect, hashtag filter, share-in, backup, "save before exit", dark mode,
rotation, no login hang (Read timed out ≈30 s), no crashes, no connections beyond the IMAP server.

---

## Slice 1 — STARTTLS must be required, not opportunistic

**Problem.** `SyncUtils.ConnectToRemote` sets only `mail.imap.starttls.enable`. JavaMail documents
that in that mode "If the server does not support STARTTLS, the connection continues without the use
of TLS" — so choosing *STARTTLS* against a server without STARTTLS logs in over plaintext
(`LOGIN user pw` visible on the wire).

**Fix** (`Sync/SyncUtils.java`, both `proto.equals("imap")` branches — those are exactly the two
STARTTLS entries of `Data/Security`, since `SSL_TLS*` uses `imaps` and `None` is excluded by the
`security != Security.None` test):

```java
props.put("mail.imap.starttls.enable", "true");
props.put("mail.imap.starttls.required", "true");   // never fall back to plaintext
```

Notes:

* `IMAPStore` checks `enableStartTLS || requireStartTLS`, so `required=true` alone is enough — keep
  both properties set, it reads better in the session dump.
* The `acceptcrt` branch already installs a `MailSSLSocketFactory` as `mail.imap.ssl.socketFactory`,
  which is the factory used for the STARTTLS upgrade, so *STARTTLS (accept all certificates)* keeps
  working; the non-acceptcrt branch keeps `ssl.checkserveridentity=true`.
* Account setup uses the same code path (`LoginThread` → `ConnectToRemote`), so a bad choice now
  fails the "Anmelden…" check instead of creating a plaintext account.
* The user-visible message will be JavaMail's own (`SSLNotSupportedException` /
  "imap server does not support STARTTLS", surfaced through `ConnectToRemote`'s catch →
  `LoginThread`'s result page / `SyncAdapter.RememberError`). **Decision to make:** either accept
  that English-only JavaMail wording, or map it to one new base string
  (`sync_error_starttls_unsupported`) and fill it in the 10 complete locales.
  Recommended: add the string — this is a security message, "STARTTLS is not supported by this
  server, refusing to send your password in clear" deserves to be readable.

**Verify.** `scripts/mock_imap_server.py` advertises
`IMAP4rev1 UIDPLUS IDLE NAMESPACE UNSELECT QUOTA LITERAL+` (no STARTTLS) and answers `cmd_starttls`
with `NO plaintext only`, so it is the exact repro: create an account with security *STARTTLS* →
must now fail with a clear error instead of connecting; `None` must still connect;
*STARTTLS (accept all certs)* must also fail. Positive case (a server that *does* offer STARTTLS)
needs GreenMail or Dovecot — not available on this host, ask the tester to re-run that one.

### 1b — adjacent, found while reading the same block (needs a device to test)

`SSL/TLS (accept all certificates)` looks broken in a mirror image of this bug, and the tester did
not cover it: `SyncUtils.ConnectToRemote` never calls `sf.setTrustAllCerts()` (only
`sf.setTrustedHosts(server)`, line 309), and for `imaps` the factory is registered as
`mail.imaps.socketFactory` (line 323, the block marked `FIXME: spelling error?`) instead of
`mail.imaps.ssl.socketFactory`, which is the key JavaMail uses for the TLS socket of an SSL store.
So that mode probably behaves exactly like plain `SSL/TLS`: an untrusted certificate is refused with
no way for the user to proceed, while the label promises otherwise.

Cheap fix in the same pass, **but only after it is reproduced on a device against a self-signed
993 server** (not reproducible against the plaintext mock): call `sf.setTrustAllCerts()` when
`security.acceptcrt` and set `mail.imaps.ssl.socketFactory`; keep or drop the old
`mail.imaps.socketFactory` entry depending on what the test shows. Report it on the MR as a known
issue either way rather than shipping an option whose label is a lie.

## Slice 2 — import/restore must handle all notes, not the first

**Problem.** In `UpdateThread.doInBackground`, the `Action.InsertMultipleMessages` loop ends with
`return true;` **inside** the `for (Uri uri : uris)` loop (line 262), so after the first note the
thread is done. Reached from both:

* Settings → Restore from Archive → `BackupRestore` → `ListActivity.onSelectedData` → `UpdateList(uris)`, and
* `ACTION_SEND_MULTIPLE` with type `message/rfc822` → `handleSendMultipleImages` in `ListActivity`.

`onPostExecute` (line 267-277) also only adds `currentNote`, so even with the loop fixed the list
would show one row.

**Fix.**

* Accumulate the notes that were imported in a field (e.g. `ArrayList<OneNote> importedNotes`),
  `continue` on per-note failure (already the pattern for `WriteMailToNew` errors), and move
  `return true;` **after** the loop (`return !importedNotes.isEmpty();`).
* `onPostExecute`: add every imported note to `notesList` at the front, oldest first so the newest
  ends up on top (`for (int i = importedNotes.size() - 1; i >= 0; i--) notesList.add(0, ...)`), then
  `notifyDataSetChanged()`.
* Keep the per-note `GetTempNumber` / `SetSaveState(SAVING)` / `WriteMailToNew` order untouched — the
  `.eml` files land in `<account>/new/` and the `TriggerSync(false)` that `ListActivity.onFinishPerformed`
  performs on `result == true` uploads them all in one sync.
* Aggregate partial failures into `ErrorMsg` (e.g. `R.string.import_notes_failed` with a count) so a
  partly successful restore is not silent.

**Verify.** `python3 scripts/mock_imap_seed.py` + a zip of ≥5 notes; restore with ALL → all five rows
appear, `files/<account>/` holds them after the sync with server uids, no row disappears without a
manual pull-to-refresh (the `justUploaded` guard in `SyncAdapter`). Also re-test the single-note paths
(share one mail, editor save) so the `Insert`/`Update` branch is untouched. Multi-mail share from the
Android share sheet: fire at `AccountListActivity` per AGENTS.md.

## Slice 3 — subject decoding: stop guessing by lowercase `=?utf`

**Problem.** `SaveNoteAndUpdateDatabase` applies the "server sent raw 8-bit headers" workaround when
the raw Subject does not contain `"=?utf"` — case-sensitively. The app itself, Apple Notes and
Thunderbird all write `=?UTF-8?…`, so the workaround is applied to a subject JavaMail has **already
decoded correctly**: `title.getBytes(ISO_8859_1)` turns `Жизнь` into `?????` and `Ü`/`ü` into an
undecodable byte → `�bung K�se ?????`. The other half: an ISO-8859-1 subject (encoded or raw) is
re-decoded as the platform UTF-8 → mojibake.

**Fix.** Move the logic into one helper in `Miscs/HtmlNote.java` (the wire-format codec is its home),
e.g. `public static String DecodeSubject(Message m)`, and use it everywhere a title comes from a
message:

1. `String title = m.getSubject();` — JavaMail already decodes every RFC 2047 encoded word
   (`=?UTF-8?B?…?=`, `=?iso-8859-1?Q?…?=`, `=?windows-1252?…`), in any case.
2. Read the raw value `m.getHeader("Subject")`. If it contains an encoded word — matched with a
   case-insensitive regex `=\?[^?]+\?[BQbq]\?[^?]*\?=` — **return the JavaMail decode untouched**.
3. Else if the raw value is pure ASCII → return as is (nothing to repair).
4. Else the server wrote raw 8-bit bytes, which JavaMail read as ISO-8859-1: take
   `title.getBytes(ISO_8859_1)` and decode them **strictly as UTF-8**
   (`CharsetDecoder.onMalformedInput(REPORT)`); on `CharacterCodingException` fall back to
   `new String(bytes, ISO_8859_1)` so a genuine Latin-1 subject stays correct instead of turning into
   `\uFFFD`.

Call sites to switch to the helper: `Sync/SyncUtils.java:434-451` (download),
`Miscs/UpdateThread.java:231` (multi-import — currently no repair at all), and
`Miscs/BackupRestore.java:331` (restore dialog preview).

**Known limitation (document, do not migrate).** `handleRemoteNotes` only writes the title for notes
it has not stored yet, so titles already garbled in the database stay garbled until the note is
re-downloaded. For the F-Droid release there are no existing users (the app is not published yet), so
no migration; note it in the changelog/FAQ for GitHub users.

**Verify.** No emulator on this host, so verify the pure function off-device: a small `javac`/`java`
harness against the `com.sun.mail:android-mail` jar from the Gradle cache, feeding crafted raw
headers and asserting the resulting title —

| raw Subject header | expected title |
|---|---|
| `=?UTF-8?B?w5hidW5nIEthc2Ug0J/RgNC40LLQtdGC?=` | `Übung Käse Жизнь` |
| `=?utf-8?q?=C3=9Cbung?=` (lowercase charset) | `Übung` |
| `=?iso-8859-1?Q?K=E4se?=` | `Käse` |
| raw UTF-8 bytes, unencoded (posteo style) | `Übung Käse` |
| raw Latin-1 bytes, unencoded | `Käse` (not mojibake) |
| `Plain title` | `Plain title` |

Then confirm on device/emulator (tester or user): account A writes "Übung Käse Жизнь", account B
opening the same folder shows it correctly in the list *and* after reopening.

## Slice 4 — delete should sync right away (optional, tester suggestion)

**Problem.** `UpdateThread.onPostExecute` line 276: `if (action == Action.Delete) result = false;`.
`ListActivity.onFinishPerformed` only calls `TriggerSync(false)` when `result` is true, so a deleted
note is only removed from the server at the next refresh or the periodic sync (6 h by default).

**Fix.** Drop that line (the row removal it was guarding already happened above it, and
`currentNote` is null for a delete and guarded by `if (!(currentNote == null))`), so a delete ends
with `TriggerSync(false)` and `handleDeletedNotes` pushes the deletion to the server immediately.
Both delete paths (list row via `ConfirmAndDeleteNote`, editor via `R.id.delete` →
`DELETE_BUTTON` → `ListActivity` line ~822) go through the same thread, so one change covers both.

**Verify.** With the mock server: delete a note, watch `onPerformSync handleDeletedNotes: … ms` in
`adb logcat -d --pid=$(adb shell pidof nl.enimatek.imapnotesx)`, confirm the message is gone
server-side (`UID STORE +FLAGSDeleted`/EXPUNGE) and the local row and `<uid>.eml` are gone from
`files/<account>/` (moved to `deleted/`). Also confirm a delete on a read-only mailbox now reports
`sync_error_read_only_folder` instead of failing silently later.

## Slice 5 — categories (metadata only)

`Email`, `Note`, `Writing` already describe the app; drop the broad `Internet` category.

* `fdroid/nl.enimatek.imapnotesx.yml` (repo copy, must stay byte-identical to the submitted recipe):
  delete line 3 `  - Internet`.
* Same one-line change in the MR branch `enimatek-nl/fdroiddata:nl.enimatek.imapnotesx` — see
  "MR mechanics" below: **this host has no GitLab credential** (`~/.git-credentials` holds GitHub
  only, `~/.config/github/token` is a GitHub token), so that edit needs either a GitLab PAT from the
  user or the GitLab web UI editor on the MR.

## Slice 6 — dark mode row text on bright note colours (optional, tester suggestion)

**Problem.** `NotesListAdapter` paints every row with the note's background colour but always uses
the editor text colour (`loadPreferenceColor("EditorTxtColor", …)`, line 493). In dark mode
`yellow` = `#D7BD16` while `EditorTxtColor` = `#E8F5E9`: contrast ≈1.7:1, and the snippet is blended
50 % into the background (line 533) which makes it worse. Same risk for `green`/`brown`/`red` in
light mode after a user switches the editor text colour to white.

**Fix.** Resolve an *effective* text colour per row from the resolved `bgColorNr`, keeping the user's
colour whenever it is readable:

```java
int effective = txtColor;
if (ColorUtils.calculateContrast(txtColor, bgColorNr) < MIN_ROW_CONTRAST /* 4.5 */) {
    effective = ColorUtils.calculateLuminance(bgColorNr) > 0.5
            ? getColor(R.color.DarkRowFallbackTextColor)   // dark text on bright note
            : getColor(R.color.LightRowFallbackTextColor); // light text on dark note
}
```

* Add the two fallback colours to **both** `values/colors.xml` and `values-night/colors-night.xml`
  (AGENTS rule: status/UI colours live in both; note-background colours must not be reused for UI).
* Blend the snippet from `effective`, not from `txtColor`.
* Do not touch the note colours themselves (referenced by name at runtime, and they invert per mode)
  and do not change the editor screen — the editor keeps the user's own text colour; only the list row
  is being made readable.

**Verify.** Device/emulator only (no emulator here): in dark mode, a `yellow` note row readable for
title, date and snippet; check `black`, `white`, `gray`, `none` rows in both modes; check a light-mode
row with the editor text colour set to white; confirm the account-overview rows are unchanged.

---

## Order of work and gates

1. Slice 1 (security) → compile + mock STARTTLS repro (plus 1b only after a self-signed-993 repro).
2. Slice 2 (data loss) → compile.
3. Slice 3 (correctness) → compile + the standalone decode harness.
4. Slice 4 (one-line) → compile.
5. Slice 6 (UI) → compile.
6. Device/emulator pass for 2, 3, 4, 6 (`scripts/dev_setup_account.py`, `scripts/dev_screenshots.py`
   if store shots change) — needs a device; this host has `~/android-sdk` + JDK 21 via sdkman but no
   emulator and no connected device.
7. Slice 5 + release and MR bookkeeping.

Build environment on this host (nothing is exported by default):

```sh
export JAVA_HOME=~/.sdkman/candidates/java/current   # 21.0.13.1+2-tem
export ANDROID_HOME=$HOME/android-sdk
export PATH=$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH
./gradlew assembleDebug        # ImapNotesX/build/outputs/apk/debug/ImapNotesX-v1.5-03-debug.apk
```

## Release + MR mechanics (after the fixes are verified)

1. `fastlane/metadata/android/en-US/changelogs/10503.txt` — mention the three fixes, no new strings
   beyond any added in slice 1.
2. `scripts/release.sh v1.5-04 10503` (bumps the version in `AndroidManifest.xml`, builds, commits,
   tags, pushes) → GitHub Actions attaches the APK to tag `v1.5-04`.
3. Update the recipe (repo copy **and** MR branch) to the new single build entry — the MR is not
   merged yet, so per the checklist only the latest version stays: `versionName: v1.5-04`,
   `versionCode: 10503`, `commit: <full hash of the v1.5-04 commit>`, `CurrentVersion(-Code)`, and the
   `Internet` category dropped; keep `prebuild` and `AllowedAPKSigningKeys` as they are.
4. Re-check the pipeline: `fdroid build` must again report the built APK matching the reference APK,
   scanner/lint/rewritemeta/checkupdates green.
5. Reply on the MR: per-point answer to `fearmikey` (fixed in 1.5-04 with commit/tag, the STARTTLS
   positive case and the dark-mode row asking them to re-check on their GreenMail setup + device),
   and update the two now-stale boxes in the MR description (reproducible build, "only the latest
   version in the metadata" now v1.5-04/10503).
6. Also worth asking the tester: `SSL/TLS (accept all certificates)` was *not* covered — the recipe
   sets `mail.imaps.socketFactory` (not `…ssl.socketFactory`) for that mode
   (`SyncUtils.ConnectToRemote`, the "FIXME: spelling error?" block), so whether accept-all-certs
   actually accepts an untrusted certificate over 993 needs its own test before we claim it.

## Not in scope

* First-import fetching bodies one note at a time and the list only redrawing after a whole sync
  (known open items in AGENTS.md).
* Parameterising the concatenated SQL in `NotesDb`.
* The empty locale files behind the 249 `MissingTranslation` lint errors.

---

## Verification results (2026-12-26, Pixel 3a)

Setup on this host: JDK 21 via sdkman, `ANDROID_HOME=~/android-sdk`, `local.properties` with
`sdk.dir`, debug APK installed on the attached Pixel 3a (Android 12, serial `975AY0ZGVM`).
The phone reaches the host mock server through a reverse forward, no LAN needed:

```sh
python3 scripts/mock_imap_seed.py
setsid python3 scripts/mock_imap_server.py --port 1143 --state /tmp/mock_state.json &
adb -s 975AY0ZGVM reverse tcp:1143 tcp:1143      # the account then uses server 127.0.0.1
ANDROID_SERIAL=975AY0ZGVM python3 scripts/dev_setup_account.py --server 127.0.0.1 --name Mock
```

`scripts/dev_setup_account.py` grew along the way, because it only ever ran on an emulator:
`ANDROID_SERIAL`/`-s` selects the device, `--server`/`--port` the address to type, `--security` the
security entry, `--expect-fail` turns the account check into a negative test, `--no-open` stops
before opening the notes; fields are now scrolled into view instead of assuming one screen height,
and the Google Password Manager prompt that lands on the result page is refused
(`autofill_service` was set to null on this test device for the same reason).

| Slice | How it was verified | Result |
|---|---|---|
| 1 STARTTLS | account form with security *STARTTLS* against the mock (CAPABILITY has no STARTTLS) | login refused, the mock log shows only `A0 CAPABILITY` and then a closed socket - **no `LOGIN` on the wire**; the result page shows `sync_error_starttls_unsupported`. *None* still connects and syncs. |
| 2 restore | Settings → Create Backup (10 notes) → Settings → Restore from Archive → `ALL` | 20 note files locally and 20 messages in the mock mailbox after the sync: **10 imported, not 1**; logcat shows a `WriteMailToNew` per message and no note was lost by the following sync. |
| 3 titles | five probe notes in the mailbox: `=?UTF-8?B?…?=` (uppercase, what the app writes), `=?utf-8?Q?…?=` lowercase, `=?iso-8859-1?B?…?=`, `=?windows-1252?Q?…?=`, plain ASCII | list rows read `Übung Käse Жизнь`, `Café naïve résumé`, `Käse Ärger`, `Grüße Spätlese`, `Plain title stays plain`. |
| 4 delete | swipe-delete of one note, no manual refresh | within the same second: `UID FETCH <uid> (UID)`, `STORE <uid> +FLAGS (\Deleted)`, `UID EXPUNGE <uid>`. |
| 6 contrast | dark mode and light mode screenshots of the notes list | the yellow rows (`#D7BD16` in dark mode) now carry dark text while the dark blue/green/pink rows keep the light editor colour; light mode is unchanged. |

### What the device test changed in the code

Slice 3 as first written was wrong and the device caught it: `getHeader("Subject")` on an **IMAP**
message can hand back the ENVELOPE value, which JavaMail has already decoded, so "no encoded word
in the raw header" does not prove the server sent raw bytes - and the ISO-8859-1 round-trip then
ate exactly the characters that prove a correct decode (`Жизнь` → `?????`, because Cyrillic has no
ISO-8859-1 representation). `HtmlNote.GetSubjectAsTitle()` now repairs a title only when every
character is inside Latin-1 *and* the bytes are valid UTF-8; anything else is kept as JavaMail
decoded it. That covers the posteo-style raw-UTF-8 header (mojibake is always within Latin-1) and a
genuine raw Latin-1 subject (bytes are not valid UTF-8 → the reading is kept).

The raw 8-bit branch could not be tested through the mock, and not for a lack of trying: writing
`.eml` files whose Subject really holds raw UTF-8 / raw Latin-1 bytes works, but the mock parses the
message with Python's `email` package before it builds the ENVELOPE, and by the time the bytes reach
the wire they are replacement characters. The app log proved it (`HtmlNote.DEBUG_SUBJECT`, off by
default, prints `decoded=<…>` next to `raw=<…>`): both sides already carried U+FFFD, so nothing the
app does with those two strings can restore the title. On a real server that puts raw bytes in the
header block, JavaMail hands them over as an ISO-8859-1 reading, every character is inside Latin-1
and the strict UTF-8 test decides between "the sender forgot to encode" and "this really was
Latin-1". That branch is therefore reasoned, not measured; `DEBUG_SUBJECT` in `HtmlNote` is the tool
to measure it against a real mailbox.

### Left to check before the release is offered to the testers

* STARTTLS against a server that **does** offer the command (GreenMail/Dovecot): the upgrade must
  still succeed, and with `accept all certificates` the `MailSSLSocketFactory` is the factory used
  for the upgrade.
* Slice 1b (`SSL/TLS (accept all certificates)`) - unchanged in this round.
* `./gradlew lintDebug` grows by 10 `MissingTranslation` errors (2 new base strings × the 5 empty
  locale files `values-bn-rIN`, `values-hi`, `values-ja`, `values-pl`, `values-ta`); expected while
  those files stay empty, see AGENTS.md.

## Second round — the folded subject (found by the title matrix, 2026-12-26)

To answer the review with more than reasoning, the title paths were put through a byte matrix on
the JVM: raw 8-bit UTF-8 / ISO-8859-1 / windows-1252 in the header, and encoded words in every
spelling.  Two rows of that matrix failed, and they were not the review's cases:

```
=?utf-8?q?Pr=C3=BCfung?==?utf-8?q?_mit_Anhang?=   ->  Prüfung=?utf-8?q?_mit_Anhang?=
=?UTF-8?B?a?=?UTF-8?B?b?= …  (any two words without whitespace between them)
```

**JavaMail decodes only the first encoded word of a group.** `MimeUtility.decodeText` works through
a header value part by part and gives up at a second `=?…?=` that follows the first without
whitespace - which is exactly how Gmail and Thunderbird fold a long subject, and what the reviewer's
"some titles are half encoded" reports look like.  Three probe notes in the mock mailbox proved it
on the phone with the v1.5-04 build: the list rows read `Prüfung=?utf-8?q?_mit_Anhang?=` and
`Die Notiz=?iso-8859-1?Q?_m=FCht?= Akkorde`.

`HtmlNote` now does the decoding itself instead of trusting `getSubject()`:

* `GetRawSubjectHeader()` reads the raw header (`getHeader("Subject")`; the charset argument of
  `getHeader` and `getRawSubject()` do not exist in the Android build of JavaMail),
* `DecodeEncodedWords()` reads every encoded word of that value - Base64 or quoted-printable via
  JavaMail's codec streams, then the bytes in the charset the word names, with the RFC 2231
  `UTF-8*EN` suffix cut off - and applies the RFC 2047 rule that whitespace between two encoded
  words is folding rather than text,
* an encoded word whose payload is not valid Base64 is left visible, because JavaMail's decoder
  silently drops the invalid characters and would turn a readable title into garbage,
* the same pass runs over `getSubject()` too: an IMAP server can deliver the title already decoded
  in its ENVELOPE, and the raw reading of that carries no encoded word to trigger the first branch
  (this is why the first attempt at the fix changed nothing on the phone).

The matrix is kept as `scripts/title_matrix/` (`run.sh`, 15 cases, plain JVM against the app's own
debug classes) - the repo has no test harness and this is the cheapest way to keep the answer to
"what does a title do with X in it" checkable.  After the fix, on the phone through a real IMAP
sync: `Prüfung mit Anhang`, `Пример`, `Die Notiz müht Akkorde`, and the six seeded notes unchanged;
a shared text with `Ümläute … ß … Ö` still round-trips and survives a refresh.

Consequence for the release: **v1.5-04 (10503) was already tagged** when this turned up, so the tag
stays as it is and **v1.5-05 (10504)** carries the fix; the fdroiddata recipe lists only that one
build entry.

## What was published (2026-12-26)

| Thing | State |
|---|---|
| GitHub tags | `v1.5-04` (10503, the five review fixes) and `v1.5-05` (10504, + the folded-title fix); both built by the release workflow, release APK signed with the project key (`d6fbc35e…c22d`, verified with `apksigner`). |
| fdroiddata MR 54493 | `metadata/nl.enimatek.imapnotesx.yml` on the MR branch = one build entry (v1.5-05 / 10504, `commit: 509bd06b…`), `Categories:` without `Internet`; the repo copy in `fdroid/` is byte-identical. Pipelines of the branch: 3249288329, 3249354819 green. |
| MR description | screenshot links moved from the `v1.5-01` tag to `main` (new screenshots with the contrast fix), "exactly one Build entry" and the pipeline line brought up to date. |
| Answers to the tester | notes 4577655770 (per-point fixes, evidence, and the two checks that need a TLS-capable server) and 4577700557 (screenshots, and the editor-text-colour question left open on purpose). |
| Store screenshots | regenerated on the Pixel 3a (`scripts/dev_screenshots.py`, which grew a serial fix and an editor check that accepts the WebView's DOM ids). |

Still open, all of them needing something this host does not have:

* STARTTLS **positive** test and `SSL/TLS (accept all certificates)` against a self-signed host —
  GreenMail or Dovecot; asked the tester for their setup.
* raw 8-bit Subject against a server that really sends unencoded header bytes (unit-tested only).
* the editor text colour on bright note backgrounds in dark mode (user-settable colour; deliberately
  untouched, raised on the MR).

## Third round — the STARTTLS error wording (tester follow-up 2026-12-26 16:05)

`fearmikey` ran the two checks this host could not do, with the v1.5-05 APK from the MR pipeline:

| Server | Security setting | Result |
|---|---|---|
| STARTTLS, trusted certificate | STARTTLS | works, `LOGIN` only after the TLS 1.3 handshake |
| STARTTLS, self-signed | STARTTLS (accept all certificates) | works, `LOGIN` only inside TLS |
| TLS, self-signed | SSL/TLS (accept all certificates) | works |
| TLS, self-signed | SSL/TLS | refused, no `LOGIN` |
| STARTTLS, self-signed | STARTTLS | refused, no `LOGIN` — **but with the wrong message** |
| No STARTTLS offered | STARTTLS (accept all certificates) | refused after `CAPABILITY`, clear message |

So both open questions are closed positively, and the encoded/folded/raw-UTF-8 titles are now also
confirmed on a device. One finding stayed:

**`ConnectionErrorMessage` over-matched.** It mapped every exception message containing `STARTTLS`
to `sync_error_starttls_unsupported` ("this server does not offer STARTTLS"), but a failed TLS
handshake also arrives as JavaMail's `MessagingException("STARTTLS failure")` wrapping
`ProtocolException("STARTTLS failure")` wrapping the `SSLHandshakeException` - so an untrusted
certificate was reported as "does not offer STARTTLS", which is not what the user has to fix.

**Fix (v1.5-06):** map only JavaMail's own "not support" wording (thrown by `IMAPStore` when the
CAPABILITY lacks the command); for every other STARTTLS failure walk the cause chain to the deepest
message and report that - the certificate problem then surfaces as "Trust anchor for certification
path not found.", exactly like the SSL/TLS modes already show it.

**Reproduced and verified here** with the new `scripts/mock_starttls_proxy.py` (see its docstring):
it adds STARTTLS to the mock's CAPABILITY, answers the command and relays the decrypted bytes -
the tester's GreenMail-proxy setup rebuilt with stdlib Python. On the Pixel 3a:

| Scenario | Expected | Result |
|---|---|---|
| STARTTLS against the bare mock (no STARTTLS) | own STARTTLS message | ✅ unchanged |
| STARTTLS against the proxy (self-signed) | certificate error | ✅ "Trust anchor for certification path not found." |
| STARTTLS (accept all certificates) against the proxy | login + sync | ✅ "Account has been added", sync over TLS |

Not needed from the tester again; asks still standing from round one: nothing beyond their own
"not repeated" list (restore, delete, dark-mode colours, physical device).

### What was published for the third round (2026-12-26 evening)

| Thing | State |
|---|---|
| GitHub | `v1.5-06` (10505, `d1b283e0`) tagged; release APK verified signed with `d6fbc35e…c22d` (apksigner). |
| fdroiddata MR 54493 | recipe on the MR branch = one build entry v1.5-06 / 10505 / `commit: d1b283e0…` (repo copy `fdroid/` byte-identical); branch pipeline 3250412139 green incl. "compared built binary to supplied reference binary successfully". |
| Reply to the tester | posted as note 4579274165: the wording fix, the three verified STARTTLS scenarios, thanks for the TLS matrix and the GreenMail front-end recipe. |
