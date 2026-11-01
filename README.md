# Session Fusion Messenger

The idea of “sensor-fusion” comes from the robotics field in which I had a chance to work, and that made me wonder if it’s possible to transfer it to cybersecurity to benefit from it.
So here is an Android prototype of Messenger which implements my idea.

## 1. Sensor Fusion concept and implementation

In robotics, sensor fusion is a combination of several sources  into a module which then processes the information or makes some decisions  based on the data it got. The main idea of this approach is that one or couple sources could give noisy or incomplete information about the surroundings, but the combination of sources solves the problem. It’s also important to specify that this project is not about the implementation of Extended Kalman Filter. It’s about a determenistic, scenatio-based decision module.

The module currently receives signals from these sources:

| Source group | Implemented observations |
| --- | --- |
| App integrity | Signing certificate and release debuggable flag |
| Runtime instrumentation | Android debugger state, and known hook libraries loaded in the process |
| Device state | Known root-artifact paths and test build keys |
| Android UI security | Screenshot callback, screen-recording callback, and obscured-touch detection |
| Google Play Integrity | App integrity, device integrity, capture risk, and overlay risk |
| Cryptographic session | Noise handshake result and QR or full-code mismatch |
| Transport | Peer and session metadata, packet sequence, packet context, and AEAD authentication |

The module will react according to the signals:

| Evidence | Session response |
| --- | --- |
| No suspicious evidence | Continue normally |
| One suspicious source | Warn the user |
| Two suspicious sources from the same threat scenario | Pause message exchange and notify the peer |
| Any critical source | End the session and clear session state |

What is also important is that the  signals from unrelated scenarios are not combined, so it provides better coverage of  threats without triggering false positives across independent security domains.


## 2. Threats addressed by the architecture

This architecture effectively addresses several potential threats.


| Threat | How it was solved |
| --- | --- |
| Man-in-the-middle during session setup | The Noise handshake establishes an encrypted channel, while QR or full-code comparison can detect peer substitution when performed through a trusted independent channel. | 
| Packet modification or forgery | “ChaCha20-Poly1305” authentication and session-bound associated data cause modified or forged ciphertext to be rejected.  |
| Replay, packet loss, or reordering | Sender validation and strictly increasing packet sequence numbers, that helps to detects invalid ordering and gaps|
| Runtime debugging or instrumentation | Debugger state, known hook-library indicators, app-integrity and device-integrity signals are used, that helps to identify if someone trying to “read” the app in real time |
| Screen capture and overlay attacks | Supported Android capture callbacks, obscured-touch checks, overlay protection, and Play app-access-risk signals helps to protect screen from recording through malware|



## 3. Architecture

This application implementing  MVVM architecture, where each module has it’s own ViewModel. But also there is a central controller called “Session Controller”, which has information about the lifecycle of the session. For cryptography was created “Noisy Session”  where all encryptions happens.

```mermaid
flowchart LR
A[Android Client A<br/>Session Controller<br/>Noise + Sensor Fusion]
B[Android Client B<br/>Session Controller<br/>Noise + Sensor Fusion]
F[(Firebase<br/>Encrypted packet relay)]
C[Cloud Functions<br/>Integrity verification + cleanup]
P[Google Play Integrity]

A <-->|Encrypted packets| F
F <-->|Encrypted packets| B
F --- C
C <--> P
```

For better protection were also used Firebase rules to control user access and validate packets identity.



## 4. Cryptography

The session protocol is “Noise_XX_25519_ChaChaPoly_SHA256”:

So basically, before starting to exchanging messages according to this protocol there have to be 3 handshakes, which is indicated in the name as “XX”.
Also, this protocol uses Curve25519 Diffie–Hellman key agreement, which can be understood from “25519”.
For encryption of messages “ChaCha20-Poly1305”  is used to guarantee confidentiality and integrity.

For the Noise handshake hash and key-derivation hash were used “SHA256”.

For every session, a new fresh local key pair is created. After they are created, a session description is included in the Noise prologue. Transport encryption additionally authenticates the session context.

The handshake hash becomes a 256-bit safety code displayed as text and QR data and before start messaging both peers have to verify it.

After the session ends, all messages, cryptographic keys and security signals are cleared from both device and Firebase.
