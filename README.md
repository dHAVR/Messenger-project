# Session Fusion Messenger

An Android prototype for temporary, encrypted conversations between two people. I borrowed the idea of sensor fusion from my work in robotics. In this app, a single sign of runtime instrumentation can trigger a warning. Two distinct sources pointing to the same problem can pause a conversation on both phones.

## Start a conversation

1. Sign in with a verified email address. Open a chat with your contact and have them accept the session on their phone.
2. Scan the QR code on each other's screens, or exchange the full session codes through an independent channel you trust. Both of you must confirm the code before sending text.
3. Keep the chat in the foreground. A session lasts up to 15 minutes. You can end it yourself, and the app also ends it after 90 seconds of local inactivity or when the activity stops.

## How the app handles risk

The app checks the signing certificate, debugger and instrumentation indicators, device state, and capture or overlay signals that the Android version supports. Google Play Integrity supplies separate app, device and app-access risk verdicts. The session controller also checks peer metadata, packet order and authentication.

| Observation | What happens in the chat |
| --- | --- |
| One qualifying suspicious source in a threat scenario | You see a warning. |
| Two distinct qualifying sources in the same scenario | The controller pauses the exchange and signals the peer when the secure channel is ready. Repeated readings from one source count once. |
| A suspicious screen-recording signal, Play capture-risk verdict or obscured touch | The controller can pause on that signal alone. |
| A critical signal, such as a release signing certificate mismatch or a packet that fails authentication | The controller ends the session. |

The monitor counts suspicious observations from participating sources with a confidence score of at least 0.55. Most readings expire after 20 seconds. After certain negative Play Integrity verdicts, the controller requires a fresh positive verdict before resuming. A pause can drop a text already in transit to the paused phone. The sender gets no delivery receipt for that text.

## Threats and defenses

| Threat | How the app responds |
| --- | --- |
| Eavesdropping at the message relay | The sender encrypts the text before it reaches Firestore. The relay can still see the participant IDs and session times. |
| Peer impersonation during setup | Scan the QR code on your contact's phone or compare the full codes through a trusted channel. A mismatch blocks confirmation. Both peers must confirm before sending text. |
| Packet tampering | The receiver checks the authentication tag against the ciphertext, session context, sender ID and sequence number. A failed tag check ends the session. |
| Replay of an earlier message | The receiver skips sequence numbers it has processed. A new session uses fresh keys, so packets from an earlier session fail authentication. |
| A modified copy of the app | The release client checks its signing certificate. The backend grants access to session packets only after Google Play Integrity recognizes the app for that participant. |
| Inspection of a running release with a debugger | If the release client detects an attached debugger, it ends the session. It also checks for known instrumentation libraries, which can trigger a warning. |
| Screen recording | The app sets Android's secure-window flag. On supported devices, a recording signal can pause the chat. A Play Integrity capture-risk verdict can also trigger a pause. |
| Tapjacking through an overlay | If Android flags a touch as obscured, the app discards it. Starting a touch on an obscured window also pauses message exchange. |

## Encryption and storage

The clients use `noise-java` with `Noise_XX_25519_ChaChaPoly_SHA256`. Each phone generates a fresh local key pair for the session. The peers complete one three-message handshake and derive the code you compare from its hash. Checking that code through a trusted channel helps you detect peer substitution.

Each direction has its own transport key. ChaCha20-Poly1305 authenticates the ciphertext together with the session context, sender ID and packet sequence number. The receiver rejects altered ciphertext and tracks gaps in the sequence. A gap can also result from delayed delivery.

The phones keep session text and drafts in memory. Closing the session clears the app's message buffers and destroys its Noise cipher states. Firestore carries handshake packets and encrypted frames. It also holds metadata such as participant IDs and expiry times. Cloud Functions remove session records and packets after closure or expiry. Account profiles, contacts and chat membership persist across sessions.

## Component architecture

### Android application

At startup, `MessengerApp` creates the shared `SessionController`, opens the Room database and builds the Dagger `AppComponent`. Dagger supplies the network and local repositories. The message screen obtains the session controller through its ViewModel factory.

### Temporary session on each phone

`ChatScreen` collects session state through `MessagesViewModel`. Both participants verify the session code before exchanging text. Plaintext messages and the current draft live in `SessionMemory`. The transport relays Noise handshake packets and encrypted session frames through Firestore.

### Shared backend

Both phones use Firestore security rules for client access. Cloud Functions use the Admin SDK to check chat membership and session expiry, record admission decisions and clean up session data.
