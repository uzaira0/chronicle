# Foreground service declarations

The open artifact Play ships has two `specialUse` services. Each needs a Play Console declaration
and a durable unlisted demo-video URL. Each posts an ongoing notification. Use synthetic enrollments
and show the study settings, consent and relevant Android permissions in each demonstration.

## DeviceUnlockMonitoringService

The service listens for device changes covered by the participant's consent. Battery, Connection
Status, Settings History and System Events can each require it independently. It records the timing
of changes such as charging, network connections, Battery Saver, airplane mode, user switches,
clock changes and Doze. Periodic checks can miss changes between checks.

With Shared Device Use and unlock prompts enabled, it also asks who is using the device after
unlock. The two choices are Study Participant and Someone Else. A delayed prompt
could attribute activity to the wrong user. Chronicle uses
neither biometrics nor screen content. These research functions do not fit a standard service type.

The service can stay running during a study pause so it can resume in the background. It records
no new study observations and issues no prompts while paused. It stops when enrollment ends or
when neither prompts nor any of the four device data types needs it.

### Demonstration

1. Accept Shared Device Use and Battery. Allow notifications and turn on Identify Device User.
   Lock and unlock, show the prompt and the Study Data Collection notification, then answer.
2. Turn off Identify Device User. Show that prompts stop but the notification remains for Battery.
3. Turn off the last optional device data type in a study where none is required, or withdraw.
   Show that the ongoing notification disappears.

## HardwareSensorService

- Functionality: sample the motion and device sensors the study requests (`sensor_*` modules) at
  the study's rate and duty cycle, and store the samples for upload to the enrolled study server.
- Why immediate/continuous: research sensor streams need sampling while the app is in the
  background; Android stops sensor listeners in a backgrounded process without a foreground service.
- Why specialUse: continuous research sampling of non-body sensors does not match a standard FGS
  type. `health` was considered and not used: the service is not a fitness or health tracker for
  the user.
- Video: enroll in a study with a sensor module requested, accept it, show the ongoing sensor
  notification, then remove the sensor module (or withdraw) and show that the service stops.

If Play rejects either `specialUse`, do not relabel it as an inaccurate service type. Redesign the
runtime around an approved API or remove that feature from the Play artifact.
