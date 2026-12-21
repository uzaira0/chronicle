# Play reviewer instructions

These instructions are reserved for a later Play review stage. A public reviewer environment,
reviewer study, and reviewer URL are not required to create or exercise the current Internal Testing
release and therefore do not gate it.

1. In Play Console App access, provide one durable reviewer-enrollment URL bound to a synthetic
   reviewer study and participant. The URL must remain accessible, reusable, maintained, and
   location-independent throughout review. Each visit mints a fresh scoped one-time app enrollment
   credential; the durable URL itself is not an API key and cannot read research data.
2. Open the link on the test device. It launches Chronicle with the study and participant fields
   filled in and displays the public HTTPS study-server destination. The code remains in the URL
   fragment and is consumed only by enrollment.
3. Tap Enroll Device. Review each study-configured data type; allow or decline as directed by the
   Play Console instructions. Confirm that the displayed server URL matches the destination named
   in the review instructions. Chronicle supports one active study/server on a device at a time;
   different researcher- or institution-operated servers can use the same published app.
4. Open Data Sharing. Sensitive OS access is requested only for an accepted module that needs it,
   and each settings jump is preceded by a separate disclosure. App Usage needs the Usage Access
   special permission: after its disclosure, Android opens Settings > Special app access > Usage
   access; turn it on for Chronicle and press Back.
5. The open artifact Play ships can also collect motion and device sensors,
   each only when the study requests it. Before review, decide which of these the reviewer study requests and list them in the
   paragraph at the end. Each one shows its own disclosure before the matching Android Settings
   page or permission dialog.
6. To review unlock identification, open Settings in Chronicle and turn on Identify Device User,
   then tap Continue on the disclosure. The prompt needs three notification settings:
   a. If Android shows "Allow Chronicle Notifications", tap Open Notification Settings and turn on
      Chronicle's notifications (on Android 13+ this also grants the notification permission;
      tap Allow if the system dialog appears instead). Press Back and turn on Identify Device User
      again.
   b. The status under the switch must read "Active". If it says the prompts are silent, tap Open
      notification settings; on the Device User Prompts page set the channel to Alert (Default)
      and turn on Pop on screen, then press Back.
   c. Lock and unlock the device. Choose Study Participant or Someone Else. Turn off
      Identify Device User and confirm that the next unlock does not trigger a prompt.
      The Study Data Collection notification stays visible if Battery, Connection Status,
      Settings History or System Events still requires monitoring. Check it again after withdrawal.
7. To withdraw, open Settings > Study Server Details > Withdraw from Study. Collection stops and
   Chronicle sends a withdrawal request to the enrolled study server. Data already collected is kept
   or erased by the study team, according to this study's withdrawal policy. Keep
   the app installed until the request is acknowledged. Uninstalling alone removes on-device data
   but does not request server deletion.

Before Play review, replace this paragraph with the exact synthetic review study identity, durable
reviewer URL, reset instructions, server hostname, allowed module list, and configuration reviewers
will see. Prove the
URL can be used repeatedly after app reinstall/reset. Never put a production participant credential,
device API key, or server secret in Play Console.
