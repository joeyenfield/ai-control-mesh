# AI Control Mesh for Android

Watch and drive your coding agents from your phone. The app keeps a list of your
agent-servers and opens each one's console on **Running agents**: read an
agent's screen, answer its prompts, start agents on your machines, and see the traffic.

It's a native shell around the console (`../ui`): the console is built for phones, so
every improvement there shows up in the app, with no second UI to maintain.

Debug builds also include a private Android Auto session monitor, with no Play Store needed; see below.

- **Your servers.** Add a server by its address (`http://192.168.1.10:9999`, a Tailscale
  name, or HTTPS). The app checks it's an agent-server before saving it, and shows
  whether each is online.
- **Switch servers.** Tap the server bar above the console, then choose a saved server.
  Names and addresses distinguish servers, and the current one is marked. The bar stays
  available during sign-in and when a server is offline. **Manage servers** opens the
  list to add or remove one. Switching opens **Running agents**, keeps saved sign-ins,
  and makes that server the one opened next time you start the app.
- **Signing in** is mandatory OIDC. The app discovers the chosen API's issuer and
  keeps its sign-in and API callback in the WebView, on this phone only. Remote
  issuers must use HTTPS; `agent-server local` on this phone may use
  `http://localhost:20000` with `http://localhost:19999`. OAuth access
  and refresh cookies are not backed up; legacy pairing codes no longer grant access.
- **Plain HTTP** is allowed, because agent-servers usually run on a LAN or Tailscale; the
  app says when a connection isn't encrypted. HTTPS with a certificate you installed on
  the phone works too.
- **Back** goes through the console's own history (closing its menu first), then to your
  servers. Links to other sites open in the browser. A redirect from HTTP to HTTPS on the
  same server stays in the app.
- **If Android stops the console's WebView**, the app keeps its server switcher and shows
  Try again. Tapping it starts a fresh WebView; it does not reload repeatedly by itself.
- **App log.** After the app closes unexpectedly, reopen it and tap **Save app log**
  on **Your servers**. Choose a folder such as Downloads, then share the saved text file.
  The app keeps recent steps and crash details private until you export the log.
- **Separate console hosting.** An initial server redirect to its HTTPS console stays
  inside the app, even on a different host. Later links to other sites still open in
  the browser. For Android Auto, save the API server's address, where sign-in cookies
  are held (for example, `https://api.example.com`).
- **Updates.** Each server says its version (`/health`). When it isn't the app's own, its
  card says **Update available** and **Update** opens that server's **Downloads** page
  (`/get`), which offers the app built for it; tapping the APK hands it to Android to
  download and install. Files the console offers are always downloaded by the system, as
  a WebView can't save them itself.

## Getting it

Open `http://<your server>/android` in the phone's browser: every agent-server hands out
the app built with it there, no sign-in needed. Its Downloads page (`/get`) has it too,
with its size and SHA-256.

## Building

`devhelpers/scripts/build-dist.sh` (`.\devhelpers\scripts\build-dist.ps1`) builds the APK with everything else,
into `dist/<version>/android/`, when it finds the SDK and a JDK; the server then offers
it on its Downloads page. The app's version is the project's (`../VERSION`), or the build's
own when tools/dist passes `-PappVersion=0.4.0+56458f9`; `versionCode` comes from its
`X.Y.Z` (0.4.0 is 400). To build it by hand:

You need the Android SDK (Android Studio installs it) and JDK 17 or 21. Point Gradle at
the SDK in `local.properties` (`sdk.dir=C\:/Users/you/AppData/Local/Android/Sdk`, or set
`ANDROID_HOME`), then:

```bash
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk (-PappVersion=... to stamp a version)
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

For a release build, create a key once
(`keytool -genkeypair -v -keystore release.jks -alias agentproxy -keyalg RSA -keysize 2048 -validity 10000`)
and a `keystore.properties` beside this file (both are gitignored):

```properties
storeFile=release.jks
storePassword=...
keyAlias=agentproxy
keyPassword=...
```

then `./gradlew assembleRelease`.

Debug builds allow `chrome://inspect` on the console's WebView, which helps when a page
looks different on the phone.

## Private Android Auto monitor

Only `assembleDebug` includes the car monitor; release builds have no car service or car
library. It needs no Play Store, Play signing or Google account: the debug key Gradle
makes on your computer signs it, and you install it yourself.

In a real car, Android Auto lists a sideloaded app only if it is a **media app** and its
developer setting **Unknown sources** is on. Car App Library (template) apps are hidden
there unless Play installed them. So the monitor is a media app, `CarMediaService`:

1. Build and install: `./gradlew assembleDebug`, then
   `adb install -r app/build/outputs/apk/debug/app-debug.apk` (or copy the APK to the
   phone and open it). Updating in place keeps your servers and sign-ins.
2. In the phone app, add your servers and sign in.
3. In Android Auto's settings on the phone (Settings, Connected devices, Android Auto),
   tap **Version** ten times to turn on developer mode. From the menu, open
   **Developer settings** and turn on **Unknown sources**.
4. In Android Auto's **Customize launcher**, tick **AI Control Mesh sessions**.
5. Reconnect to the car. The app is in the launcher with the other media apps.

Choose a server to see its recent sessions, open first: agent and project, open/ended/error
status, request count and model. **Open** means the session has not ended, not that the
agent is currently generating. The list refreshes every 15 seconds while shown. Tapping a
session reads its summary aloud (text-to-speech) and shows its shared terminal as the
now-playing picture: the bottom of the agent's screen, long lines wrapped, redrawn every
two seconds while output arrives. It's watch-only, like a viewer in the console that may
not type. A media app's artwork is the only picture Android Auto shows from a sideloaded
app (maps draw on a surface that only Play-installed navigation apps get), so it's small:
read it while parked. "Hey Google, play <server name> on AI
Control Mesh sessions" reads that server's open and ended counts. There are no
launch buttons or keyboard; typing is the voice reply below.

**Answer agents by voice.** Once you open AI Control Mesh sessions in the car, the app
watches your saved servers for the rest of the drive (a silent "Watching your agents"
notification on the phone; it stops when the car disconnects). When an agent asks
something, or finishes and waits for you, Android Auto announces it as a message:
"Claude Code on laptop: Do you want to make this edit?". Choose **Reply** and dictate;
Android Auto reads your reply back before sending it, and the app types it into that
agent's terminal followed by Enter. A lone number ("two", "option 2") presses that key
instead, which is how agents' numbered choices answer. **Mark as read** silences that wait.
Reply only appears for sessions you may type into, and the server checks that again when
it arrives. If the reply can't be delivered, a message says why.

- Turn on notifications for the app (the root of the car app says so when they're off).
- Android 12 and later only let the app keep watching after you switch the car to another
  media app (music) if its battery use is **Unrestricted** (Settings, Apps, AI Control
  Mesh, Battery). Otherwise it watches while AI Control Mesh sessions is open in the car.

The monitor reuses the phone's sign-in and the server's sharing permissions; only
Android Auto itself, checked by its signing certificate, can open the list. The car renews
the sign-in itself, as the console does; after 30 days unused, sign in on the phone again while parked. The phone must still be able to reach
your server (for example over Tailscale); Android Auto supplies no server access. Do
setup while parked, never operate the phone while driving.

If it is missing from the car's launcher:

- Check the installed variant: only `app-debug.apk` has the monitor. The distribution
  builder chooses release when `android/keystore.properties` exists, debug otherwise.
- Check **Unknown sources** is still on (Android Auto updates can reset developer
  settings), and the app is ticked in **Customize launcher**. Disconnect and reconnect.
- Capture `adb logcat | grep -iE "CarMedia|gearhead|MediaBrowser"` while connecting.
  `Refused media browser client` means something other than Android Auto tried to read it.

### Template screens for the Desktop Head Unit

The earlier Car App Library screens (`CarSessionsService`) are still in the source, but
turned off: real cars hide sideloaded template apps. Build with
`./gradlew assembleDebug -PcarTemplates=true` to turn them on, and try them on Google's
[Desktop Head Unit](https://developer.android.com/training/cars/testing/dhu): start
Android Auto's head unit server on the phone, run `adb forward tcp:5277 tcp:5277`, then
run the SDK's `desktop-head-unit`. The service registers in the navigation category only
so a development host discovers it; it is not navigation.

Run parser tests with `./gradlew testDebugUnitTest` (`.\gradlew.bat` on Windows); run
Android lint with `./gradlew lintDebug`. Gradle needs a full JDK 17 or 21 (with `javac`),
not only a JRE.

## Layout

```text
app/src/main/java/dev/agentproxy/app/
  ServersActivity.kt   the servers list: add (checked against /health), remove, reopen the last one, update notices
  ConsoleActivity.kt   one server's console in a WebView: sign-in cookie, Back, offline screen, external links, downloads
  Servers.kt           the stored servers, and checking an address is an agent-server (and its version)
  Insets.kt            keeping content clear of the system bars (Android 15 draws edge to edge)
app/src/main/res/      layouts, the console's colours (light and dark), the network security config
app/src/debug/        private Android Auto media service, template service, session fetch and parser, manifest, resources
app/src/testDebug/    car session parser tests
```
