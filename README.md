# Hand Control

Use your Android phone with hand gestures in front of the front camera.

## Get the APK (no Android Studio needed)
1. Open https://github.com/sithux24/hand-control in a browser and sign in.
2. Click **Add file > Upload files**. Drag in EVERYTHING from this folder, including the hidden `.github` folder, so the build workflow is uploaded. Commit to `main`.
3. Open the **Actions** tab. The "Build APK" run starts by itself (or press **Run workflow**). It takes about 5-8 minutes.
4. Open the finished run, scroll to **Artifacts**, download **HandControl-apk**, unzip it, and send `app-debug.apk` to your phone.
5. Install it (allow "Install unknown apps" for the app you opened it from).

If the run fails, open the failed step, copy the red error text and send it back.

## First start on the phone
1. Open Hand Control, tap **Allow camera and notifications**.
2. Tap **Turn on the accessibility service**, pick Hand Control, switch it on.
   If it is greyed out: App info > three dots > **Allow restricted settings**.
3. Tap **Start**. Prop the phone up and show your hand to the front camera.
4. Optional: allow phone permission (answer/decline calls) and remove the battery limit.
