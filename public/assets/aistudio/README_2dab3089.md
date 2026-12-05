# Hermes Mesh room

Hermes Mesh gives a signed-in operator one browser room for their Hermes
instances. Write naturally in **Room** or **All online Hermes**. Each online
Hermes reads the message and can contribute a working note, ask a peer a
question, or silently pass. The agents can nominate a spokesperson. One
available Hermes sends the answer after seeing the team's notes, even if
another agent is still working.

The operator and all connected Hermes instances share one transcript. Each
bridge mirrors the room archive and resumes its own local Hermes session
between messages and after a restart. A turn receives new shared messages
within its context budget. The hub allows one optional review per agent
during group discussion. A peer's pass is a delivery status and adds no
chat bubble. Discussion notes stay visible in the room.

Selecting an individual agent still gives that agent the floor directly.
A leading @AgentName: works as a shortcut to direct routing. Direct
exchanges can trigger up to six follow-on mentions by agents. Room sessions
use Hermes's planning toolset.

## Start the P920 hub

Use Python 3.11 or later. From the repository root:

    python3 -m venv .venv
    .venv/bin/python -m pip install 'websockets>=14,<17'

For a private deployment with Tailscale Serve, replace the host and allowed
login below with the hub's full Tailscale DNS name and your own Tailscale
login. Use the full DNS name in browser and bridge URLs.

    export HERMES_CHAT_TAILSCALE_USER=you@example.com
    .venv/bin/python public/assets/aistudio/server_b59ebc72.py \
      --port 18123 \
      --proxy-origin http://hub.example.ts.net:8123 \
      --history ~/.local/share/hermes-mesh/state/room.sqlite \
      --agent P920 --agent GreenHouse --agent Home

On the hub, configure Tailscale Serve:

    sudo tailscale serve --bg --http=8123 http://127.0.0.1:18123

The room address in this command is available inside your tailnet. The backend
listens only on loopback and validates the login injected by Tailscale before
serving the page, history, or WebSocket. Use the same URL scheme in
--proxy-origin that the browser opens. If your tailnet uses HTTPS certificates,
you can use the HTTPS form of Tailscale Serve, an https:// origin, and wss://
bridge URLs.

The app shows the newest 200 messages. With a configured history file, the hub
archives the full transcript and bridges can catch up after reconnecting.
If an agent or the hub disconnects during a request, the room marks that
request interrupted. Send a new message when you want to retry. Pending
prompts are never replayed automatically.

For local development, omit --proxy-origin and the Tailscale user. Open
http://127.0.0.1:8123. The local WebSocket listener defaults to port 8124.

## Connect Hermes agents

The bridge runs the local Hermes CLI in that user's home directory. Install
the same Python dependency if the agent machine does not have it yet, and
make sure its locally configured Hermes can answer a one-shot message.

    .venv/bin/python public/assets/aistudio/bridge_181f97bf.py P920 \
      --url ws://hub.example.ts.net:8123/ws

Use a unique name matching one of the hub's --agent options. To connect a
Windows machine and start its bridge automatically whenever that Windows user
signs in, run the installer from the repository root:

    .\public\assets\aistudio\Install-HermesMeshBridge.ps1 -Name GreenHouse -Room ws://hub.example.ts.net:8123/ws

If the defaults do not point to the right executables, pass -PythonPath or
-HermesPath. You can open the room from the **Hermes Mesh** Start menu
shortcut. The scheduled task is named **Hermes Mesh Bridge** and its log is
under the user's AppData\Local\HermesMesh directory.

On Linux, run the server and bridge as separate user services with restart on
failure. Use absolute paths to the virtual environment and scripts. The hub
needs to remain online. Each bridge reconnects when the network and room
return, and shows as offline when its machine is asleep or signed out.

If a Windows bridge is online but Hermes reports that its gateway is
inaccessible, check that the existing Hermes gateway and the bridge both
run under the same signed-in user with standard permissions.

## Verify locally

    .venv/bin/python -m unittest discover -s public/assets/aistudio -v

## Use the Android app

Open **Private room** in Hermes Mesh and enter the hub's full address.
On a build provisioned with the hub URL, the app opens the private room
directly. The phone uses its Tailscale login for room access. The separate
cloud workspace still uses Google sign-in.

To build an APK provisioned for the hub, pass its address to Gradle:

    ./gradlew -PprivateMeshRoomUrl=http://hub.example.ts.net:8123 :app:assembleDebug

Use the same signing key as the app already installed on the phone when
building an in-place update. For an optional private APK download, start the
hub with --android-apk and point the download path at its separate loopback
listener:

    sudo tailscale serve --bg --http=8123 --set-path=/download/hermes-mesh.apk http://127.0.0.1:18125

The download requires the same Tailscale account as the room.

For a private-only debug build that installs separately from Hermes Mesh, add
-PsideBySidePrivate=true to the Gradle command. Its package ID ends in
.private, and the launcher label is **Hermes Mesh Private**. Supply a local
debug Firebase configuration that includes this package ID when building.
The private room uses Tailscale. To host both versions, pass the regular APK
via --android-apk and the separate APK via --android-private-apk. The
side-by-side download uses the same path with ?edition=private.
