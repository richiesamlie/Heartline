# Heartline Privacy Policy

**Version 3 · Effective with the emergency contacts update**

Heartline is built so that **your health data stays on your devices**. This policy explains what
Heartline processes, where it is kept, and your choices. It applies to this unofficial fork's
Heartline phone and watch apps published at https://github.com/richiesamlie/Heartline (based on
Heartline by Selin).

## Summary
- We **don't run any server** for Heartline. We don't have an account system, and we **never
  receive** your health data.
- Heartline has **no analytics, no advertising, no tracking and no crash reporting SDKs**.
- Your data leaves your devices **only when you choose** to export or share it.
- The only network request Heartline makes itself is the **update check** in the GitHub builds
  (on phone and watch; disabled in Google Play builds), and it sends no personal data.

## Optional emergency contacts
You can choose up to three trusted people and select the details each may receive. The phone stores
contact settings encrypted using Android Keystore. It stores a history of alerts and keeps
per-recipient technical results for up to 30 days, cleaned up at startup. Full reset removes the
directory and history. SMS copies held by recipients, carriers or messaging apps are outside
Heartline's control.

With your permission, the GitHub edition can send separate SMS messages from your default SIM on
request or after a 60-second cancellation period. The Play edition opens a draft for you to send.
SMS may incur charges and is not end-to-end encrypted. Location is optional. Heartline requests it
during help requests or when you start a 30-second accuracy test. The phone uses Android location
providers and, where available, Google Play services. On supported watches running the GitHub
edition (stripped in the Google Play build), you can choose watch GPS for a request while the SOS
screen stays open. The watch sends a short-lived location fix to the requesting paired phone. Heartline keeps fixes in memory and does not add coordinates to diagnostic
logs or health history. The location and any personal notes you choose to send remain in the SMS.
With separate opt-in, direct SMS can send one additional location message per eligible contact
within a minute if the first position was missing or a better fix arrives. The GitHub edition can
include location while the app is closed if you allow background access. A map link discloses
coordinates to the map provider when opened. You can turn sharing off at any time.

## 1. Data Heartline processes
| Data | Why | Where it is stored |
|---|---|---|
| **Profile:** name or nickname, birth date, sex, height, weight, preferences | Greetings, age- and sex-dependent calculations (body composition, heart rate ranges), names on reports | Phone, and a copy on the paired watch |
| **Sensor readings:** ECG waveforms and results, PPG-based blood pressure estimates and features, heart rate, inter-beat intervals and HRV, blood oxygen, skin temperature, stress, body composition, motion used to check you are still | The features of the app | Watch until synced, then the phone |
| **Sleep tracking:** Health Services sleep/activity transitions, 30-second motion and heart-rate epoch summaries from 20 Hz accelerometer and passive HR, estimated sleep bouts, naps, and sleep stage estimates (Wake / Light / Deep / REM) | Automatic sleep summaries, trends, and stage estimates | Watch until synced, then the phone |
| **Your entries:** cuff readings for calibration, symptoms, notes | Calibration and your history | Phone (calibration also on the watch) |
| **Settings:** alerts, thresholds, goals, update channel | App behaviour | Phone and watch |
| **Health answers** from the monitoring setup (heart-rate lowering medicine, atrial fibrillation, pacemaker or ICD, a lung condition, endurance training, pregnancy; each optional to disclose with "not sure") | Adapting the background checks so they don't give false or useless notices | Phone and watch only: not in data exports or diagnostic logs |
| **Diagnostic logs** (if on, see section 3) | Fixing problems you report | Phone and watch, until exported or deleted |

Heartline reads sensors on the watch through the Samsung Health Sensor SDK 1.4.1, Android Health
Services (`com.google.android.wearable.healthservices`), and Android hardware motion sensors
(accelerometer, gyroscope, and rotation vector, including low-power 20 Hz hardware-batched
accelerometry for sleep stage estimates). Heartline does not read from or write to Samsung Health
or Google Fit. **Android Health Connect** integration is strictly optional and **off by default**
(see section 2).

## 2. How the data moves
- **Watch ↔ phone:** records are sent directly between your paired devices through Google's
  Wearable Data Layer (Google Play services). They are not sent to us.
- **Android Health Connect (optional, off by default):** if you turn on *Settings → Health Connect*
  and grant permissions, Heartline writes supported wellness measurements locally to Android Health
  Connect on your phone (heart rate, HRV, blood pressure estimates, blood oxygen, wrist skin
  temperature where supported, sleep and stages, body composition, and non-zero steps). Single-lead
  ECG waveforms, rhythm labels, stress scores, and health alerts stay only inside Heartline. If you
  also enable *Import weight and height*, Heartline reads newer weight and missing height entries
  from other apps on your phone. Deleting a record or clearing history/resetting Heartline also asks
  Health Connect to remove copies Heartline wrote.
- **Backups:** Heartline opts out of Android cloud backup, so its data is not copied to your
  Google account. The flip side: if you lose or reset a device, the data on it is gone unless you
  exported it.
- **Exports and sharing:** Files are prepared locally on request. The optional assistant
  shortcuts query Android locally for installed assistant apps (`com.anthropic.claude`,
  `com.openai.chatgpt`, `com.google.android.apps.bard`, `ai.x.grok`, and standard share targets)
  solely to show icons on your device; tapping one sends the selected measurement as text, or an
  ECG or report as a PDF, with a question directly to the chosen app. Its privacy policy governs
  that information. You can turn off assistant shortcuts or PDF attachments in Settings. Other
  exports go only to a destination you select.

## 3. Diagnostic logs
To help fix problems, the apps can keep a **diagnostic log** on each device: what the app did,
errors, connection and sensor states, measurement values (for example ECG quality or blood
pressure features) and the raw sensor values of each measurement. Your name and birth date are
removed before anything is written.
- It is **on by default for beta versions** and **off for stable versions** until you agree when
  the app asks. Change it any time in Settings → Help & diagnostics.
- It is kept compressed and uses at most 150 MB on the phone and 50 MB on the watch (less when
  the device is low on space); older entries are removed first. The watch moves its finished
  parts to your phone over the watch connection, where they take up to 300 MB more; they never
  leave your two devices this way.
- Logs are **never sent automatically** to anyone. *Export logs* saves one zip file containing
  `phone.log`, `watch.log`, raw sensor `sessions/`, saved measurements (`records/`), and sleep
  epoch/stage diagnostics (`sleep/sleep_epochs.csv`, `sleep/sleep_stages.csv`) into a folder you
  choose; while profile names and birth dates are redacted from logs, the archive contains your
  measurement and sensor data and should not be posted publicly without removing sensitive files.
- Turning diagnostic logs off, or *Delete logs*, erases them on both devices.

## 4. Network access
- **Update check (GitHub version only):** in GitHub builds, both the phone app (once a day and
  when you tap *Check now*) and the standalone watch updater (when checking or installing on the
  watch) ask `api.github.com` for the list of releases at `richiesamlie/Heartline` and may download
  a verified APK from `github.com` or GitHub's release-asset hosts. Like every web request, this
  reveals your IP address and basic device information (user agent) to GitHub, under
  [GitHub's privacy statement](https://docs.github.com/site-policy/privacy-policies/github-general-privacy-statement).
  No health data or identifiers are sent. You can turn automatic checks off in Settings → Updates.
- **Links** you open (for example to the source code or to this policy) open in your browser.
- The **Google Play version** doesn't make any network request of its own; Google Play handles
  updates.

## 5. Permissions
| Permission | Used for |
|---|---|
| Body sensors / health data (heart rate, SpO₂, skin temperature, additional Samsung health data) | Taking the measurements you start, and the background health monitoring you turn on: heart rate, rhythm, blood oxygen, skin temperature and stress |
| Android Health Connect (`android.permission.health.WRITE_*`, optional `READ_WEIGHT` / `READ_HEIGHT`) | Optional on-device sync to Health Connect when turned on in *Settings → Health Connect* (off by default); never sent to Heartline servers |
| Background health data (`BODY_SENSORS_BACKGROUND`, `READ_HEALTH_DATA_IN_BACKGROUND`) | Health monitoring notices (heart rate, rhythm, blood oxygen, temperature, stress) while you're not using the app |
| Physical activity (`ACTIVITY_RECOGNITION`) | Checking movement during measurements, automatic sleep and activity state tracking, and 20 Hz accelerometer sleep epoch collection |
| High sampling rate sensors (`HIGH_SAMPLING_RATE_SENSORS`) | Reading fast watch IMU/motion sensors during precise and quick blood pressure measurements |
| Foreground services (`FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_HEALTH`, `FOREGROUND_SERVICE_DATA_SYNC`, `FOREGROUND_SERVICE_LOCATION`) | Keeping active background rhythm checks on the watch (`health`), in-app update downloads on the phone (`dataSync`, GitHub builds only), and opted-in emergency countdown/refinement location (`location`, GitHub builds only) running reliably |
| Notifications (`POST_NOTIFICATIONS`) | Alerts, reminders and update notices |
| SMS and exact alarms (`SEND_SMS`, `SCHEDULE_EXACT_ALARM`, GitHub builds only) | Send requested messages from the default SIM and time the 60-second cancellation window |
| Display over other apps (`SYSTEM_ALERT_WINDOW`, GitHub builds only, optional) | Show the floating 60-second cancel countdown over other apps during automatic trusted-contact alerts if opted in |
| Approximate or precise location, optional background location (`ACCESS_COARSE_LOCATION`, `ACCESS_FINE_LOCATION`; watch GPS and phone background location on GitHub builds only) | Test location and include phone or watch location in selected help messages only |
| Vibration, wake locks, and boot completed (`VIBRATE`, `WAKE_LOCK`, `RECEIVE_BOOT_COMPLETED`) | Measurement feedback, completing sensor capture windows, restoring monitoring schedules after watch reboot, recovering interrupted emergency alerts after phone restart, and completing emergency dispatch/watch-help handoffs |
| Internet, install apps (`INTERNET`, `REQUEST_INSTALL_PACKAGES`, GitHub version only) | Checking for, downloading and installing updates |

You can revoke any permission in the system settings. The related features stop working.

## 6. Retention and deletion
Your data is kept on your devices until you delete it. The watch only keeps measurements until
they have reached the phone. **Settings → Delete all data** on the phone removes all your
measurements, and you can delete single records at any time. Uninstalling Heartline removes
everything it stored on that device, including your profile and settings.
We can't delete data you have exported or shared, because we never had it.

## 7. Children
Heartline is intended for adults (18+) and is not directed at children.

## 8. Security
Data is stored in the app's private storage, protected by Android's app sandbox and your device
lock. Updates downloaded from GitHub are checked against published SHA-256 checksums before
installation. Please report vulnerabilities as described in [SECURITY.md](../SECURITY.md).

## 9. Your rights
Because all data is under your control on your devices, you can access, export, correct and
delete it yourself at any time from the app. If you have a question or request, contact us below.

## 10. Changes
We'll update this policy when Heartline's data practices change. The version number changes with
every update, and the app asks you to accept the new version.

## 11. Contact
Open an issue at https://github.com/richiesamlie/Heartline/issues. For anything sensitive, use
[private reporting](https://github.com/richiesamlie/Heartline/security/advisories/new).
