# Patronora mail (Android)

A native Android email client (Kotlin + Jetpack Compose) that talks directly to your mail servers over IMAP and SMTP.

## Build
Requirements: JDK 17, Android SDK platform 34 + build-tools (Android Studio installs these), and network access to Google Maven / Maven Central the first time.

Android Studio: open this folder (Koala or newer), let Gradle sync, press Run.

Command line (Gradle 8.7 via the included wrapper):

    export JAVA_HOME=/path/to/jdk17
    export ANDROID_HOME=/path/to/Android/Sdk      # or put sdk.dir=... in local.properties
    ./gradlew assembleDebug                       # Windows: gradlew.bat assembleDebug

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. Install it with
`adb install -r app/build/outputs/apk/debug/app-debug.apk`.

## Releases and in-app updates
One-time setup (without it, GitHub Actions still builds a debug APK):

1. Make a signing key and keep a backup. If it is lost, installed apps can no longer be updated.
   `keytool -genkeypair -keystore release.keystore -alias patronora -keyalg RSA -keysize 4096 -validity 10000`
   If this repository is **public**, add only `SIGNING_KEYSTORE_BASE64` and `SIGNING_PASSWORD` from step 3:
   releases are published here, and step 2, `RELEASE_TOKEN` and `UPDATE_REPO` are not needed.
2. Create a public repository that will hold only released APKs.
3. In this repository's Actions settings add the secrets `SIGNING_KEYSTORE_BASE64` (`base64 -w0 release.keystore`),
   `SIGNING_PASSWORD` and `RELEASE_TOKEN` (fine-grained token, Contents read and write on the public repository only),
   and the variable `UPDATE_REPO` (`owner/name`).

Every push to `main` then publishes a signed release. The app checks once a day and from Settings > Updates.
The first signed build must be installed by hand after removing the old debug app.

## Google sign-in (optional)
1. In Google Cloud, enable the Gmail API, set up the consent screen and create an OAuth client of type **Android**:
   package `app.imapmail`, SHA-1 of your signing key (`keytool -list -v -keystore release.keystore`).
2. In that client's Advanced settings, enable **Custom URI scheme**.
3. Add the repository variable `GOOGLE_CLIENT_ID` and push to `main`.

The mail scope is restricted by Google: while the consent screen is in "Testing", only listed test users can
sign in and they must sign in again every 7 days. Wider use needs Google's verification.

## Features

**Reading and organizing**
- Any IMAP/SMTP account; server settings are guessed for Gmail, Outlook, Yahoo, iCloud and Zoho
- Multiple accounts, with a combined "All inboxes" view
- Folder drawer, pull to refresh, paged list, Unread and Starred filters
- Search by sender, subject and recipient (optionally message body)
- Conversation grouping by subject (Settings > Group by conversation)
- Swipe right to archive (or mark read if the account has no Archive folder), swipe left to delete
- Long-press to select: archive, delete, mark read or unread, star, snooze, move
- Undo for delete, archive, move and send (delay is set in Settings)
- Snooze: hide a message until later; it returns unread with a notification
- Offline cache of message lists and opened messages

**Writing**
- Compose, reply, reply all, forward; Cc and Bcc
- Attachments when composing (up to 20 MB total); large downloads stream to disk
- Drafts autosave to your server's Drafts folder and can be reopened from there
- Per-account signatures
- Contact suggestions built from mail you have received and sent
- Send later (scheduled send) and an Outbox to edit, retry or cancel queued messages

**Background and notifications**
- New-mail notifications every ~15 minutes (WorkManager)
- Optional instant notifications using IMAP IDLE (foreground service with a quiet notification)
- Home-screen widget with the unread count and newest unread messages
- Mail rules (move, mark read, star, delete by sender, recipient or subject) applied to new mail

**Security and appearance**
- App lock with fingerprint, face or screen lock; hides the app in the app switcher
- Light, dark or system theme
- Credentials and settings in Keystore-backed encrypted storage
- Messages are drawn natively in the app (no web view): one scrolling surface with the header, attachments and body. Remote images are blocked until you tap "Load remote images" (per message) or turn on Settings > Always load remote images. Inline (cid:) images always show.

**Claude (optional)**
- Summarize a message or a conversation, and draft a reply in a tone you pick
- Uses your own API key (Settings > Claude). Message text is sent to Anthropic only when you use these features.

## Notes
- Gmail, Outlook, Yahoo and iCloud need an app password and IMAP enabled on the account.
- Google sign-in needs your own client ID (see above). Microsoft sign-in is not included.
- Not yet included: multiple Cc/Bcc address book, search across all accounts at once beyond the Inbox, other interface languages (some Bangla screens still show English error messages and dates), Microsoft sign-in.
- Notifications: one per message with Mark read / Archive / Delete buttons, grouped per account with "Mark all read". Background work (15-minute check, instant service, scheduled mail, snoozes) is restored after a reboot or an app update; where Android refuses to start the instant service straight after boot, the 15-minute check keeps running.
- Compose formatting: `**bold**`, `__italic__`, `[text](https://...)` and `- ` bullets (toolbar buttons insert them; signatures use them too). Messages with formatting go out as plain + HTML; others stay plain text. Reopening a saved draft shows its plain-text version.
- `mailto:` links and the Share menu (text, links, photos, files) open the compose screen.
- The combined inbox loads further pages as you scroll; it only shows messages newer than the oldest loaded message of every account that still has more, so there are no gaps.
- Sign-in makes one attempt per tap when the server says "too many attempts / blocked", then waits 5 minutes.
- Database upgrades must be Room migrations (see `AppDb.MIGRATIONS`); only a downgrade resets the database.

## Email rendering pipeline (native, no WebView)
- `data/MailParser.kt` picks the body (alternative / related / mixed), decodes charsets, finds inline resources.
- `data/MailDom.kt`, `data/MailCss.kt`, `data/MailLayout.kt` turn the HTML into native blocks: paragraphs with styled runs, boxes with backgrounds/borders/padding, quotes, lists, tables (side by side when they fit, stacked when they would not) and images. Basic CSS is honoured: `<style>` rules with class/id/tag/descendant selectors, inline styles, `!important`, colours, sizes, alignment. Colours are checked against the background they sit on, so dark and light app themes stay readable.
- `ui/MailBodyView.kt` draws those blocks with Compose; `data/MailImages.kt` decodes cid/data/remote images (remote: https only, private addresses refused, only when allowed).
- `ui/MessageScreen.kt` puts header, attachment chips and body in one scrolling column.
- `data/MailHtml.kt` keeps the shared helpers (tokenizer, entities, text <-> HTML). Its `render` sanitiser is no longer used for display (see the comment on the object).

Not supported natively: CSS media queries, floats, absolute positioning, web fonts, background images, animated GIFs, SVG, forms. Layout is a good approximation of how mail apps show messages, not a browser.

## Testing
Offline JVM tests (no Android SDK needed) cover MIME parsing, the native HTML/CSS layout engine, cid images, charsets (including Bangla), cache JSON compatibility and attachment-index stability:

    tools/offline-tests/run.sh

It compiles the real `Models.kt`, `MailHtml.kt`, `MailParser.kt`, `MailDom.kt`, `MailCss.kt`, `MailLayout.kt`, `LoginHelper.kt`, `RichText.kt`, `MessageBuilder.kt` and `MailRepository.kt` with `kotlinc` (1.9.x) against `javax.mail.jar`, `javax.activation.jar`, an `org.json` jar and the coroutines jar bundled with kotlinc, regenerates the `.eml` fixtures with `make_fixtures.py` (Python 3, stdlib only) and runs 230 checks. Jar locations are set with the `LIBS` and `KOTLINC` environment variables (see the top of `run.sh`).

Not covered by any automated test: the Compose screens (`MessageScreen.kt`, `MailBodyView.kt`), image decoding (`MailImages.kt`), on-device appearance and scrolling performance with very large messages, and IMAP against a live server.
