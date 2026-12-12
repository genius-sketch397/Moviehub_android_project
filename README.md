# Movie Hub (Android Studio project)

## Build an APK with GitHub Actions
1. Open the **Actions** tab in this repository.
2. Select **Build APK**.
3. For a manual build, tap **Run workflow** and select the `main` branch.
4. When the run finishes successfully, open it and download the **MovieHub-debug-apk** artifact.

The workflow installs JDK 17, Android SDK 34, and Gradle 8.7, then runs
`gradle assembleDebug`. It does not require a Gradle wrapper script.

## Build locally in Android Studio
Open this repository as an Android project and allow Gradle sync to finish.
The project uses Android Gradle Plugin 8.5.2, Kotlin 2.0.10, and Java 17.
The first sync needs internet to download Gradle, Android SDK components, and dependencies.

## Project structure
- `app/src/main/assets/www/index.html` — Movie Hub web app
- `app/src/main/assets/adblock/hosts.txt` — ad/tracker block list
- `app/src/main/java/com/moviehub/app/` — Android Kotlin source
- `app/src/main/res/` — layouts, icons, menus, and values
- `.github/workflows/build.yml` — automatic APK build workflow

The APK is a debug build. It can be installed for testing; a release APK should be
signed separately before distribution.
