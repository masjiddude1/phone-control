# Phone Control

An Android app that lets an AI (Claude or any MCP client) read your screen, tap, swipe, type,
press Back/Home and open apps. It runs an MCP server on the phone at 127.0.0.1:8765,
and a tunnel makes it reachable at https://<tunnel>/mcp/<secret-key>.

## Setup
1. Install PhoneControl.apk.
2. Open the app, tap "Open Accessibility settings", and turn on "Phone Control (AI)".
   If it says "Restricted setting", go to App info, tap the 3 dots, choose "Allow restricted settings", and retry.
3. Wait for the address to appear, then tap "Copy address". In Claude, go to Settings > Connectors > Add custom connector and paste it.

The app has a built-in cloudflared quick tunnel, so you don't need Termux.
The address changes after a reboot or a service restart; just re-paste it when that happens.
Works on 64-bit ARM phones, which is nearly every Android phone from the last several years.

## Tools
read_screen, screenshot (Android 11+), tap_element, tap, long_press, swipe, scroll, type_text,
press_key, open_app, open_url, list_apps, wait

## Safety
- The server only listens on localhost. Every request needs the 32-character secret key in the URL.
- The "AI may control this phone" switch is a kill switch. You can also turn off the accessibility service.
- Password fields are never typed into. Protected screens like banking apps can't be screenshotted.
- A notification shows whenever the service is on, and the app keeps an activity log.

## Build
Install the Android SDK (platform 35, build-tools 35), then run: gradle assembleRelease
