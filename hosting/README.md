# BUFT Smart Bus Tracker — Firebase Hosting download site

Permanent download page for the Android APK.

- Firebase project: `buft-smart-bus-tracker`
- Expected permanent URLs after deploy:
  - Landing page: https://buft-smart-bus-tracker.web.app/
  - Direct APK: https://buft-smart-bus-tracker.web.app/Bus-Tracker.apk
  - (Firebase also serves the same site at https://buft-smart-bus-tracker.firebaseapp.com/)

## Files

- `public/index.html` — landing page (crest, logo, features, Download APK button)
- `public/Bus-Tracker.apk` — current APK copy (replace with each new release, keep this exact filename so the permanent link never changes)
- `public/assets/` — crest, logo, banner images
- `firebase.json` — hosting config: APK content-type + no-cache headers so students always get the newest APK
- `.firebaserc` — default project `buft-smart-bus-tracker`

## Update the APK

```bash
cp ../Bus-Tracker-vX.Y.Z.apk public/Bus-Tracker.apk
firebase deploy --only hosting
```

## Deploy (first time)

```bash
cd ~/workspace/Bus-Tracker-Android/hosting
firebase login          # sign in as the project owner account
firebase deploy --only hosting
```

Note: Firebase Hosting must be enabled once for the project (Firebase Console → Hosting → Get started) if it has never been used.
