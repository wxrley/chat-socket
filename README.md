<p align="center">
  Language:
  <a href="README.md">English</a> | 
  <a href="README.pt.md">Português</a>
</p>

# Chat Socket
**Chat Socket** is a real-time chat application for **local networks**, written in Java with a JavaFX interface.
It has two parts, a **server** started on one machine and a **client** that each user opens to connect with a
username and the server's IP. Messages are sent to the server, which **broadcasts** them to all connected clients
in real time, and the chat reports when a user **joins, leaves, or reconnects**.

Validation begins at the **login screen**, where the server's IP is checked before any connection is attempted,
accepting only **IPv4, IPv6, or localhost** and rejecting invalid addresses. The username is validated
**on the client and again on the server**, which refuse blank names, names longer than **20 characters**, names
with control characters such as line breaks (which could inject false lines into the server log or into other
users' chat), and the reserved name **"System"**. Duplicate usernames are rejected too, so two users cannot use
the same name at the same time.

The server is **authoritative** and does not trust the data it receives. Every message is
**rebuilt on the server** before being broadcast, so a client cannot impersonate another user or forge a system
message, and blank messages or messages longer than **4096 characters** are discarded. Objects arriving over the
network are also restricted to a **list of allowed classes** during deserialization, as a defense against
gadget-chain attacks.

Concurrency is handled with **virtual threads (Java 25)**. Each client runs on its own thread, with no thread
pool, and each connection has a **dedicated send queue**, so a slow client does not delay delivery to the others;
if its queue fills up, messages to that client are dropped instead of blocking the rest. If the connection is
lost, the client **reconnects automatically**, trying up to **ten times at three-second intervals**, and disables
the input field until the session is restored.

The project is limited to **LAN and educational use**. Traffic is unencrypted (no TLS), the only
identity check is username uniqueness, and message history lives only for the duration of the session.

## Tech Stack
**Language / Platform**
- Java 25
- Maven

**User Interface**
- JavaFX 25.0.4
- FXML
- CSS

**Communication**
- TCP/IP Sockets
- Java Object Serialization

**Concurrency**
- Virtual Threads

**Testing**
- JUnit 6.1.0
- TestFX 4.0.18
- JaCoCo 0.8.15

## Structure
```
📁 chat-socket/
├── 📁 .github/
│   └── 📁 workflows/
│       ├── release.yaml
│       └── tests.yaml
│
├── 📁 screenshots/
│   ├── Screen1.png
│   ├── Screen2.png
│   ├── Screen3.png
│   └── Screen4.png
│
├── 📁 src/
│   ├── 📁 main/
│   │   ├── 📁 java/
│   │   │   └── 📁 com.wxrley/
│   │   │       ├── 📁 client/
│   │   │       │   ├── ChatController.java
│   │   │       │   ├── ClientFXMain.java
│   │   │       │   ├── ClientLauncher.java
│   │   │       │   ├── Connection.java
│   │   │       │   ├── LoginController.java
│   │   │       │   ├── MessageBuffer.java
│   │   │       │   └── MessageCell.java
│   │   │       │
│   │   │       ├── 📁 config/
│   │   │       │   └── Config.java
│   │   │       │
│   │   │       ├── 📁 enums/
│   │   │       │   ├── ConnectionStatus.java
│   │   │       │   └── MessageType.java
│   │   │       │
│   │   │       ├── 📁 exception/
│   │   │       │   └── AuthenticationException.java
│   │   │       │
│   │   │       ├── 📁 model/
│   │   │       │   ├── Message.java
│   │   │       │   └── User.java
│   │   │       │
│   │   │       ├── 📁 server/
│   │   │       │   ├── ClientHandler.java
│   │   │       │   ├── Server.java
│   │   │       │   ├── ServerController.java
│   │   │       │   ├── ServerFXMain.java
│   │   │       │   └── ServerLauncher.java
│   │   │       │
│   │   │       └── 📁 utils/
│   │   │           ├── AlertUtils.java
│   │   │           ├── IoUtils.java
│   │   │           ├── IpValidator.java
│   │   │           ├── ListViewUtils.java
│   │   │           ├── SceneUtils.java
│   │   │           └── UncaughtLogger.java
│   │   │
│   │   └── 📁 resources/
│   │       ├── 📁 css/
│   │       │   └── theme.css
│   │       │
│   │       ├── 📁 fxml/
│   │       │   ├── chat.fxml
│   │       │   ├── login.fxml
│   │       │   └── server.fxml
│   │       │
│   │       └── 📁 images/
│   │           ├── LogoChat.png
│   │           └── LogoServer.png
│   │
│   └── 📁 test/
│       └── 📁 java/
│           └── 📁 com.wxrley/
│               ├── 📁 client/
│               │   ├── ChatControllerTest.java
│               │   ├── ChatControllerUiTest.java
│               │   ├── ConnectionIntegrationTest.java
│               │   ├── ConnectionReconnectSoakTest.java
│               │   ├── FakeServer.java
│               │   ├── FxmlWiringTest.java
│               │   ├── FxToolkitSmokeTest.java
│               │   ├── MessageBufferTest.java
│               │   └── MessageCellTest.java
│               │
│               ├── 📁 config/
│               │   └── ConfigTest.java
│               │
│               ├── 📁 model/
│               │   ├── MessageTest.java
│               │   └── UserTest.java
│               │
│               ├── 📁 server/
│               │   ├── ClientHandlerSecurityTest.java
│               │   ├── ConcurrencyStressTest.java
│               │   ├── FakeClient.java
│               │   ├── ServerLifecycleIntegrationTest.java
│               │   └── StressProbes.java
│               │
│               └── 📁 utils/
│                   ├── IoUtilsTest.java
│                   ├── IpValidatorTest.java
│                   ├── SceneUtilsTest.java
│                   └── UncaughtLoggerTest.java
│
├── CLAUDE.md
├── pom.xml
├── README.md
└── README.pt.md
```

## Installation
> [!TIP]
> Pre-built client and server for Linux, macOS and Windows. The Java runtime is bundled, so a separate Java installation is not required. \
> To run without building from source, download the [pre-built release](https://github.com/wxrley/chat-socket/releases/latest) and run the executable directly.

**1.** Check if **Java 25** and **Maven** are installed on your machine:
> To confirm, run in the terminal:
> ```bash
> java -version
> mvn -version
> ```
> If not installed, download [Java 25](https://www.oracle.com/java/technologies/downloads/#java25) or [Maven](https://maven.apache.org/download.cgi).

**2.** Download or clone the repository:
> ```bash
> git clone https://github.com/wxrley/chat-socket.git
> ```

## Running
> [!IMPORTANT]
> **Connection between remote networks** \
> To connect with friends outside your local network (WiFi), use a **VPN** such as [Radmin VPN](https://www.radmin-vpn.com/) or [Hamachi](https://www.vpn.net/).
>
> **How it works:** \
> **1.** All participants join the **same VPN network**. \
> **2.** The **Server** shares its **VPN IP** with the clients. \
> **3.** **Clients** use that IP on the login screen to connect.

### Option 1 — Via Terminal (Maven)
**1.** Navigate to the project root and run the command to start the Server:
> ```bash
> mvn javafx:run -P server
> ```
> The server opens a window. Click the **Start** button.

**2.** In another terminal, run the Client:
> ```bash
> mvn javafx:run -P client
> ```
> Enter the **Username** and the **server IP**.

**3.** To run the automated tests:
> ```bash
> mvn test
> ```
> Runs all tests. \
> On a machine without a display, use `xvfb-run -a mvn test`. \
> To run a specific class:
> ```bash
> mvn test -Dtest=UserTest
> ```

### Option 2 — Via IDE (IntelliJ, Eclipse, VS Code, etc.)
**1.** Open the project folder in your preferred IDE. \
**2.** Open the `ServerLauncher.java` file and click **Run** to start the server. \
**3.** Click the **Start** button. \
**4.** Then, open the `ClientLauncher.java` file and click **Run** to start the client. \
**5.** Enter the **Username** and the **server IP**. \
**6.** To run all the tests, right-click the `src/test/java` folder and select **Run 'All Tests'**. \
**7.** To run a specific class, open the test file and click **Run**.

## Screenshots
<table align="center">
  <tr>
    <td><img src="screenshots/Screen1.png" width="1000"/></td>
    <td><img src="screenshots/Screen2.png" width="1000"/></td>
  </tr>
  <tr>
    <td align="center"><b>Login Screen</b></td>
    <td align="center"><b>Chat Screen</b></td>
  </tr>
  <tr>
    <td><img src="screenshots/Screen3.png" width="1000"/></td>
    <td><img src="screenshots/Screen4.png" width="1000"/></td>
  </tr>
  <tr>
    <td align="center"><b>Error Screen</b></td>
    <td align="center"><b>Server Screen</b></td>
  </tr>
</table>
