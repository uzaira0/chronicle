# Data Safety form source of truth

This draft covers the Play build (`openRelease`). Reconcile it against the final AAB and every
supported deployment model before approval and submission. In Play's terminology, data sent from the device to an enrolled Chronicle
server is "collected" even when encrypted and used only for research.

## Top-level answers

Owner rulings 2026-11-04: Chronicle does not collect Play's **User IDs** (identifiers of an
identifiable person, such as an account name) or **Fitness info** (exercise or physical activity);
raw sensor samples and the study's participant reference are not declared as either. Version 95 adds the
step counter (`android_sensor_step_counter`, cumulative steps since boot from the platform sensor); whether its
samples change the Fitness info answer is the owner's decision. It does collect
**Other user-generated content**. It does not collect **Other app performance data**. The
Console form follows the upstream declaration for the remaining types.

- Does the app collect or share required user data types? **Yes — collects.**
- Is all collected user data encrypted in transit? **Yes.**
- Can users request deletion through the Play app? **Yes.** Open Settings > Study Server Details >
  Withdraw from Study. Withdrawing stops collection at once and sends an authenticated withdrawal
  request to the enrolled study server. Data already collected is kept or erased by the study team,
  according to this study's withdrawal policy. Keep the app installed until the request is
  acknowledged; uninstalling alone removes on-device app data but cannot send a server withdrawal or
  deletion request.
- Does the app share user data? The artifact supports one active consented study per installation
  and can send that study's records directly to its researcher- or institution-operated server.
  The app publisher is not automatically the study sponsor, server operator, or recipient, so a
  **No** answer is not a safe package-wide default. Declare the applicable types as
  **shared** unless the Play account owner and counsel document that every supported transfer
  satisfies Play's user-initiated/prominent-disclosure exception. Record that determination with the
  submission evidence.
- Ads, marketing, sale, or advertising profiles: **None.**

## Data types to mark as collected

Every module below can be requested by a study on the open artifact that Play ships
(`play_variant` in `privacy.properties`). A study can mark any module required, so each type is
answered **Required** unless the owner documents that every supported study offers it as optional.

| Play data type | Chronicle evidence (module) | Collected/shared | Purpose |
| --- | --- | --- | --- |
| Device or other IDs | Random UUID generated for each enrollment (`random_device_id`) | Collected and shared | App functionality; fraud prevention, security, and compliance |
| App activity > App interactions | App Usage (`android_usage_events`) covers Activity Resumed, Activity Paused, Activity Stopped, User Interaction, Shortcut Invocation, Foreground Service Start, Foreground Service Stop, Continuing Foreground Service, Rollover Foreground Service, Standby Bucket Changed, End of Day, Continue Previous Day, System Interaction, Chooser Action, Slice Pinned Priv, Slice Pinned App, Activity Destroyed, Flush to Disk, Locus ID Set and App Component Used when Android supplies them. In-App Sections (`android_usage_events_activity_class`) supplies the activity class independently. Notifications (`android_notifications`) covers Notification Seen and Notification Interruption. | Collected and shared | App functionality and analytics |
| App activity > Installed apps | Package names in usage and network-usage records | Collected and shared | App functionality |
| App activity > Other actions | Shared Device Use answer and its time interval (`android_user_identification`), bytes sent and received per app (`android_app_network_usage`) | Collected and shared | App functionality, analytics |
| App activity > Other user-generated content | Device-sharing declaration at enrollment and changes in Settings, optional responses about gaps in uploads | Collected and shared | App functionality |
| App info and performance > Crash logs | App-crash, native-crash and app not responding (ANR) counts with first/last occurrence times (`android_upload_diagnostics`); no stack traces | Collected and shared with the enrolled study server | App functionality; analytics |
| App info and performance > Diagnostics | Device brand, model, product and Android/API version at enrollment, battery and connection changes, and the sensor list when the study requests hardware sensors. Settings History (`android_device_settings`) covers Configuration Change events and fields, screen size in pixels, density, rotation, sound, accessibility, battery saver, location-services state, thermal state and free/total storage. Chronicle Diagnostics (`android_upload_diagnostics`) covers upload issues, process exits, app version changes, usage-log reads, background limits and prompt outcomes. | Collected and shared with the enrolled study server | App functionality and analytics |

In Original Chronicle, with consent to App Usage, the study receives every usage-log event Android supplies
(types 0–31) under App Usage. This includes the originating app and timing of Notification Seen and
Notification Interruption, screen and keyguard changes, startup, shutdown, User Unlocked, User Stopped
and Configuration Change even with Notifications, System Events and Settings History off.
The records omit notification content, configuration values, foreground service classes and standby bucket
values. A change to the bucket still has a timestamp. In-App Sections requires separate consent.

Outside Original Chronicle, System Events (`android_device_lifecycle`) covers Screen Interactive, Screen Non-interactive, Keyguard Shown, Keyguard Hidden, Device Startup, Device Shutdown, User Unlocked, User Stopped, low memory, user or profile switches, manual clock changes, Doze and Android updates.
User Interaction (notification actions, widget taps, media controls), Chooser Action (the app picked in the Share menu), Standby Bucket Changed and Slice Pinned entries are App Usage. Android 11 and later give Chronicle no Shortcut Invocation entries.
The activity class on app open and close entries is In-App Sections: only the name of the section of an app, never what is on the screen.
Notification Seen and Notification Interruption are Notifications. No notification title or text is collected.
Charging and low battery events are Battery, network connection and airplane mode changes are Connection Status, and Battery Saver and configuration changes are Settings History. Settings History only records settings and never changes them.

The app keeps a live local view of queue, retry, and connection state. When the participant allows Chronicle Diagnostics and a research-data upload
fails, it also stores a separate record of that failure containing the affected upload family, failure category
and count, first/last occurrence, HTTP status when available, and bounded exception class. That record is later transmitted to the
exact enrolled study server under the active participant/device enrollment and retained there through the study’s data-retention period or explicit erasure, as disclosed
in the approved-module registry and the study consent.
The same diagnostic channel sends bounded app-crash, native-crash and app not responding (ANR)
counts with first/last occurrence times. These are first-party crash reports even without a
crash-reporting SDK or stack traces.
Participant identity and device identity come from the authenticated request rather
than being duplicated inside the diagnostic body; the destination is inherent in the authenticated
connection. Server URLs, free-form error text, invitation secrets, API keys, authorization tokens,
passwords, and stack traces are not diagnostic fields.

Do **not** mark precise/approximate location, contacts, SMS/MMS, call logs, photos/videos, voice or
sound recordings, music or other audio files, files and documents, web browsing history, search
history, financial information, emails, messages, health info (Health Connect, sleep) or music/media
titles, audio playback status, Interaction Events module records or Notification Activity module records: no module in this artifact collects them and the artifact
requests no permission that reads them. The sensor ceiling is 200 Hz; the app does not request
HIGH_SAMPLING_RATE_SENSORS. The location-services setting is an on/off state, not a
location.

## Handling details for every collected type

- Processing is not ephemeral: Chronicle queues study records in encrypted local storage. After
  upload, the device may retain an encrypted copy until the server confirms backup coverage
  or releases the copy. Low storage can cause earlier removal of accepted copies. Pending
  uploads are never evicted to free space. Erasure or uninstall can also remove local data.
- Sensor availability reports have no durable queue before upload. Accepted reports can
  be held for backup like other records.
- At enrollment, “Does anyone else use this device?” records a yes or no answer. The study also
  receives later changes made in Settings with their original times. Neither answer enables or
  disables unlock prompts. Shared Device Use depends on study settings and participant consent.
- If the study enables “Why did this device send nothing?”, the participant can report that the
  device was off, lost, broken or with someone else. The study receives a form ID, the start of the
  gap, the selected reason and the time of the answer. Both forms retain unsent answers for retry
  after a temporary interruption.
- Shared Device Use at unlock offers Study Participant and Someone Else. Its answers have their
  own queue and upload. Each record includes the answer, the times the question appeared and
  was answered, and the interval the answer covers. The server matches each answer
  to events in its time interval when preparing the combined download. Disabling unlock prompts
  does not stop the foreground service if an accepted device data type still needs it.
- Collection is disclosed for the active study in its consent, enrollment module review, and
  Data Sharing UI.
- The enrollment screen displays the destination server, and sensitive-access disclosures say that
  records are uploaded to the enrolled study server shown during enrollment.
- Optionality must be answered per type: study modules can be required for enrollment or optional.
  Do not blanket-answer
  "optional" if the reviewer study marks a type required.
- Retention follows the IRB-approved protocol and consent. In-app withdrawal stops collection at once.
  Data already collected is kept or erased by the study team, according to the study's withdrawal
  policy. Uninstalling stops future collection and removes on-device app data but does not request server deletion.
  Legal or research-integrity retention must be described by the study consent and handled by the
  named research team.

## Owner to-do

- Change Play Console's **Can users request deletion through the app?** answer from **No** to **Yes**.
- Remove **Other app performance data** from the Console form.
- Use this exact deletion guidance: **"In Chronicle, open Settings > Study Server Details > Withdraw from
  study. Withdrawing stops collection at once and sends a withdrawal request to your study server.
  Data already collected is kept or erased by the study team, according to this study's withdrawal
  policy. Keep Chronicle installed until the request is acknowledged. Uninstalling alone does not
  request server deletion. Contact the research team named in your consent for questions."**

## SDK audit

The open artifact includes AndroidX/Android platform libraries only. It links no Google Play services
or Health Connect client library: Health Connect, Activity Recognition and Sleep ship in the research
build alone, and `:app:verifyNoGoogleSdkRuntime` fails if they reach the open runtime. It includes no ads SDK, analytics SDK,
Crashlytics, Firebase, attribution SDK, or social SDK. Re-run the release runtime SBOM and this
audit for every AAB; `scripts/play-upload.py check` refuses an AAB whose permissions or special
services differ from `privacy.properties`.
