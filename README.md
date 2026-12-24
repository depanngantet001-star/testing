# Kairos Monitoring App

Aplikasi Android untuk monitoring smartphone dengan fitur lengkap seperti RAT (Remote Access Tool) yang bisa di-mirror ke dashboard.

## Fitur Utama

### 1. **Live Screen Mirroring**
- Capture layar real-time menggunakan MediaProjection
- Stream ke server dengan JPEG compression
- Frame rate: ~2.7 fps (360ms interval)
- Auto-downscale ke 480px width untuk menghemat bandwidth

### 2. **Live Camera Streaming**
- Mendukung kamera depan dan belakang
- Switch camera via `CameraService.switchCamera()`
- Frame rate: ~2 fps (500ms interval)
- Resolusi: 640x480

### 3. **Call Log Monitoring**
- Capture semua panggilan (masuk, keluar, tak terjawab)
- Real-time call tracking via `CallReceiver`
- Simpan history dengan nama kontak
- Sinkronisasi ke dashboard

### 4. **SMS & Chat Monitoring**
- Capture SMS real-time via `SmsReceiver`
- Baca WhatsApp notifications via `NotificationListener`
- Dukungan untuk:
  - WhatsApp & WhatsApp Business
  - Telegram
  - Messenger
  - Instagram
  - Google Messages
  - Samsung Messages

### 5. **Location Tracking**
- GPS tracking real-time
- Background location support
- Speed monitoring
- Behavior analysis (berjalan, berkendara, dll)

### 6. **Audio Recording**
- Record microphone audio (5 detik per cycle)
- Base64 encoding untuk transmission
- Send to server via API

### 7. **Device Information**
- Battery level & charging status
- WiFi connection info
- Installed/uninstalled apps monitoring
- Gallery info (latest photos)

### 8. **Notification Monitoring**
- Capture semua notification dari aplikasi messaging
- Extract sender dan message content
- Deduplication untuk hindari duplicate entries

## Arsitektur

```
com.kairos.monitoring/
├── MainActivity.kt           # Main activity dengan WebView
├── LocationService.kt        # Foreground service untuk location & telemetry
├── ScreenCaptureService.kt   # Screen mirroring via MediaProjection
├── CameraService.kt          # Camera streaming (front/back)
├── PhoneDataCollector.kt     # Call log & SMS collector
├── NotificationCollector.kt  # WhatsApp/notification listener
├── SmsReceiver.kt           # Real-time SMS capture
├── CallReceiver.kt          # Real-time call tracking
├── CameraPermissions.kt     # Camera permission helper
├── CaptureStore.kt          # SQLite database for captured data
├── Config.kt                # Configuration & constants
└── Net.kt                   # HTTP utilities
```

## Permissions

Aplikasi memerlukan izin berikut:

### Location
- `ACCESS_FINE_LOCATION`
- `ACCESS_COARSE_LOCATION`
- `ACCESS_BACKGROUND_LOCATION`

### Media & Sensors
- `CAMERA`
- `RECORD_AUDIO`
- `READ_MEDIA_IMAGES` (Android 13+)
- `READ_EXTERNAL_STORAGE` (Android 12-)

### Communications
- `READ_CALL_LOG`
- `READ_SMS`
- `RECEIVE_SMS`
- `READ_CONTACTS`
- `READ_PHONE_STATE`
- `CALL_PHONE`
- `SEND_SMS`

### System
- `FOREGROUND_SERVICE`
- `FOREGROUND_SERVICE_LOCATION`
- `FOREGROUND_SERVICE_MEDIA_PROJECTION`
- `FOREGROUND_SERVICE_CAMERA`
- `FOREGROUND_SERVICE_MICROPHONE`
- `POST_NOTIFICATIONS`
- `INTERNET`
- `ACCESS_WIFI_STATE`
- `ACCESS_NETWORK_STATE`
- `ACTIVITY_RECOGNITION`
- `QUERY_ALL_PACKAGES`

## API Endpoints

Aplikasi mengirim data ke server di `http://103.151.141.194:7777`:

### Telemetry Update
- **URL**: `/api/update`
- **Method**: POST
- **Payload**: JSON dengan deviceId, location, battery, wifi, speed, behavior, galleryInfo, micData

### Screen/Camera Stream
- **URL**: `/api/screen`
- **Method**: POST
- **Payload**: JSON dengan deviceId, type, timestamp, image (base64)

### Poll Commands
- **URL**: `/api/poll`
- **Method**: POST
- **Payload**: JSON dengan deviceId

### Commands yang Didukung
- `GET_CALLS` - Ambil call log
- `GET_SMS` - Ambil SMS
- `GET_WHATSAPP` - Ambil WhatsApp messages
- `GET_SCREENSHOT` - Capture screenshot
- `START_LOCATION` - Start location tracking
- `STOP_LOCATION` - Stop location tracking
- `SCREEN_RECORD` - Record screen
- `CAMERA_FRONT` - Switch to front camera
- `CAMERA_BACK` - Switch to back camera

## Data Storage

Data disimpan di SQLite database (`kairos_capture.db`):

### Messages Table
- source: wa, wa_chat, sms, notif
- pkg: package name
- app: app label
- chat: chat/conversation name
- sender: sender name/number
- body: message content
- ts: timestamp
- dir: direction (in/out)
- via: capture method (notif, sms, sms_realtime)
- dedupe: unique hash untuk prevent duplicates

### Calls Table
- ckey: unique key (number:timestamp)
- number: phone number
- name: contact name
- type: call type (1-7)
- duration: call duration in seconds
- ts: timestamp
- sim: SIM info

## Configuration

Edit `Config.kt` untuk mengubah:

```kotlin
// Server URLs
BASE_URL = "http://103.151.141.194:7777"

// Frame rates
MIRROR_FRAME_INTERVAL_MS = 360L      // Screen: ~2.7 fps
CAMERA_FRAME_INTERVAL_MS = 500L      // Camera: ~2 fps

// Image quality
MIRROR_JPEG_QUALITY = 42
CAMERA_JPEG_QUALITY = 50

// Sync intervals
TELEMETRY_INTERVAL_MS = 15_000L      // 15 seconds
CHAT_SYNC_INTERVAL_MS = 30_000L      // 30 seconds
```

## Building

```bash
# Debug build
./gradlew assembleDebug

# Release build
./gradlew assembleRelease

# Clean build
./gradlew clean build
```

APK akan tersedia di:
- Debug: `app/build/outputs/apk/debug/app-debug.apk`
- Release: `app/build/outputs/apk/release/app-release.apk`

## Installation

1. Install APK ke device:
```bash
adb install app/build/outputs/apk/debug/app-debug.apk
```

2. Grant semua permissions saat pertama kali run

3. Enable Notification Access untuk app:
   - Settings → Apps → Kairos → Notification access

4. App akan otomatis start services dan mulai monitoring

## Dashboard Integration

Server harus support:
-接收 JSON POST requests
- Handle base64 image data
- Store dan display real-time updates
- Send commands via poll endpoint

## Notes

- Semua data dikirim via HTTP (cleartext) - pertimbangkan HTTPS untuk production
- Screen capture memerlukan user permission via MediaProjection dialog
- Camera streaming memerlukan CAMERA permission
- Background location memerlukan explicit user grant
- Battery optimization mungkin perlu disabled untuk best results

## Future Enhancements

- [ ] HTTPS support
- [ ] Offline mode with sync when online
- [ ] Encrypted data storage
- [ ] Remote command execution
- [ ] Audio call recording
- [ ] Video recording
- [ ] Contact list sync
- [ ] Calendar monitoring
- [ ] App usage tracking

## License

Private project - All rights reserved

## Support

For issues or questions, contact the development team.