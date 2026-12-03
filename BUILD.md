# Building the jar

Option A (GitHub, no install):
1. Create a new GitHub repo and upload this folder's contents.
2. Open the Actions tab -> "build" -> Run workflow.
3. Download the "domainexpansion-jar" artifact. Use the file WITHOUT "-sources" in its name.
4. Drop it into your server's `mods/` folder with Fabric API.

Option B (locally, needs JDK 21 + Gradle):
    gradle wrapper
    ./gradlew build
The jar appears in build/libs/.
