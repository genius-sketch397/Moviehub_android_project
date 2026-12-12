# Movie Hub (Android Studio project)

## Build and run
1. Install Android Studio: https://developer.android.com/studio
2. File > Open, choose this MovieHub folder, wait for the Gradle sync to finish
   (the first sync downloads Gradle and the Android SDK pieces, so it needs internet).
   If Android Studio offers to upgrade the Android Gradle plugin, you can accept or ignore it.
3. Plug in your phone (USB debugging on) or start an emulator, then press the green Run button.
4. To make an APK: Build > Build Bundle(s) / APK(s) > Build APK(s).

## Where things are
- app/src/main/assets/www/index.html   your Movie Hub page (replace this file to update the app)
- app/src/main/assets/adblock/hosts.txt   ad and tracker domains (add one domain per line)
- BrowserActivity.kt   the in-app browser: shield, redirect/pop-up prompts, external-browser menu
- MainActivity.kt      hosts your HTML and sends every outside link to the in-app browser
- Downloads.kt / DownloadsActivity.kt   downloads are stored inside the app and listed under "Downloads"

## Notes
- Saved Favourites links, the Favourites password and playlists from the old HTML-to-APK app
  do not carry over. This app has its own storage.
- Shield is per site. Tap the shield in the browser bar to turn it off for that site, tap again to turn it back on.
