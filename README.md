# Movie Hub (Android Studio project)

## Build an APK with GitHub Actions
1. Open the **Actions** tab in this repository.
2. Select **Build APK**.
3. For a manual build, tap **Run workflow** and select the `main` branch.
4. When the run finishes successfully, open it and download the **MovieHub-debug-apk** artifact.

The workflow installs JDK 17 and Android SDK 34, installs the official Gradle 8.7 wrapper files,
then builds the debug APK with `./gradlew assembleDebug`.

## Build locally
1. Install Android Studio and open this project.
2. Or, from the project folder, run `sh get-wrapper.sh` once. The script downloads the official
   Gradle 8.7 wrapper scripts and JAR, verifies the JAR's SHA-256 checksum, and installs them.
3. Run `./gradlew assembleDebug` (or `gradlew.bat assembleDebug` on Windows).

The first build needs internet to download Gradle, Android SDK components, and dependencies.
The Gradle distribution checksum is pinned in `gradle/wrapper/gradle-wrapper.properties`.

## Project structure
- `app/src/main/assets/www/index.html` — Movie Hub web app
- `app/src/main/assets/adblock/hosts.txt` — ad/tracker block list
- `app/src/main/java/com/moviehub/app/` — Android Kotlin source
- `app/src/main/res/` — layouts, icons, menus, and values
- `.github/workflows/build.yml` — automatic APK build workflow

The APK is a debug build. It can be installed for testing; a release APK should be
signed separately before distribution.
