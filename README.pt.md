<p align="center">
  Language:
  <a href="README.md">English</a> | 
  <a href="README.pt.md">Português</a>
</p>

# Chat Socket
O **Chat Socket** é um aplicativo de chat em tempo real para **redes locais**, escrito em Java com interface em
JavaFX. Ele possui duas partes, um **servidor** iniciado em uma máquina e um **cliente** que cada usuário abre
para se conectar com um nome de usuário e o IP do servidor. As mensagens são enviadas ao servidor, que as
**retransmite** a todos os clientes conectados em tempo real, e o chat informa quando um usuário
**entra, sai ou se reconecta**.

A validação começa na **tela de login**, onde o IP do servidor é verificado antes de qualquer tentativa de
conexão, aceitando apenas **IPv4, IPv6 ou localhost** e rejeitando endereços inválidos. O nome de usuário é
validado **no cliente e novamente no servidor**, que recusam nomes vazios, nomes com mais de **20 caracteres**,
nomes com caracteres de controle como quebras de linha (que poderiam injetar linhas falsas no log do servidor ou
no chat dos demais usuários) e o nome reservado **"System"**. Nomes duplicados também são rejeitados, de modo que
dois usuários não podem usar o mesmo nome ao mesmo tempo.

O servidor é **autoritativo** e não confia nos dados que recebe. Toda mensagem é **recriada no servidor** antes
de ser retransmitida, então um cliente não consegue se passar por outro usuário nem forjar uma mensagem de
sistema, e mensagens vazias ou com mais de **4096 caracteres** são descartadas. Os objetos que chegam pela rede
também ficam restritos a uma **lista de classes permitidas** durante a desserialização, como defesa contra
ataques de gadget chain.

A concorrência é tratada com **virtual threads (Java 25)**. Cada cliente roda na própria thread, sem pool de
threads, e cada conexão possui uma **fila de envio dedicada**, de modo que um cliente lento não atrasa a entrega
aos demais; se a fila dele enche, as mensagens destinadas a ele são descartadas em vez de bloquear o restante.
Se a conexão é perdida, o cliente se **reconecta automaticamente**, tentando até
**dez vezes em intervalos de três segundos**, e desabilita o campo de digitação até que a sessão seja
restabelecida.

O projeto é limitado ao **uso em rede local e educacional**. O tráfego não é criptografado
(sem TLS), a única verificação de identidade é a unicidade do nome de usuário e o histórico de mensagens existe
apenas durante a sessão.

## Stack de Tecnologias
**Linguagem / Plataforma**
- Java 25
- Maven

**Interface de Usuário**
- JavaFX 25.0.4
- FXML
- CSS

**Comunicação**
- TCP/IP Sockets
- Java Object Serialization

**Concorrência**
- Virtual Threads

**Testes**
- JUnit 6.1.0
- TestFX 4.0.18
- JaCoCo 0.8.15

## Estrutura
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

## Instalação
> [!TIP]
> Cliente e servidor pré-compilados para Linux, macOS e Windows. O runtime do Java vem embutido, portanto não é necessário instalar o Java separadamente. \
> Para executar sem compilar, baixe a [versão pré-compilada](https://github.com/wxrley/chat-socket/releases/latest) e rode o executável diretamente.

**1.** Verifique se o **Java 25** e o **Maven** estão instalados em sua máquina:
> Para confirmar, execute no terminal:
> ```bash
> java -version
> mvn -version
> ```
> Caso não estejam instalados, baixe o [Java 25](https://www.oracle.com/java/technologies/downloads/#java25) ou [Maven](https://maven.apache.org/download.cgi).

**2.** Baixe ou clone o repositório:
> ```bash
> git clone https://github.com/wxrley/chat-socket.git
> ```

## Execução
> [!IMPORTANT]
> **Conexão entre redes remotas** \
> Para conectar com amigos fora da sua rede local (WiFi), utilize uma **VPN** como [Radmin VPN](https://www.radmin-vpn.com/br/) ou [Hamachi](https://www.vpn.net/).
>
> **Como funciona:** \
> **1.** Todos os participantes entram na **mesma rede VPN**. \
> **2.** O **Servidor** compartilha seu **IP da VPN** com os clientes. \
> **3.** Os **Clientes** usam esse IP na tela de login para se conectarem.

### Opção 1 — Via Terminal (Maven)
**1.** Navegue até a raiz do projeto e execute o comando para iniciar o Servidor:
> ```bash
> mvn javafx:run -P server
> ```
> O servidor abre uma janela. Clique no botão **Start**.

**2.** Em outro terminal, execute o Cliente:
> ```bash
> mvn javafx:run -P client
> ```
> Digite o **Nome de Usuário** e o **IP do servidor**.

**3.** Para rodar os testes automatizados:
> ```bash
> mvn test
> ```
> Executa todos os testes. \
> Em uma máquina sem display, use `xvfb-run -a mvn test`. \
> Para rodar uma classe específica:
> ```bash
> mvn test -Dtest=UserTest
> ```

### Opção 2 — Via IDE (IntelliJ, Eclipse, VS Code, etc.)
**1.** Abra a pasta do projeto na sua IDE preferida. \
**2.** Abra o arquivo `ServerLauncher.java` e clique em **Run** para iniciar o servidor. \
**3.** Clique no botão **Start**. \
**4.** Em seguida, abra o arquivo `ClientLauncher.java` e clique em **Run** para iniciar o cliente. \
**5.** Digite o **Nome de Usuário** e o **IP do servidor**. \
**6.** Para rodar todos os testes, clique com o botão direito na pasta `src/test/java` e selecione **Run 'All Tests'**. \
**7.** Para rodar uma classe específica, abra o arquivo de teste e clique em **Run**.

## Capturas de Tela
<table align="center">
  <tr>
    <td><img src="screenshots/Screen1.png" width="1000"/></td>
    <td><img src="screenshots/Screen2.png" width="1000"/></td>
  </tr>
  <tr>
    <td align="center"><b>Tela de Login</b></td>
    <td align="center"><b>Tela do Chat</b></td>
  </tr>
  <tr>
    <td><img src="screenshots/Screen3.png" width="1000"/></td>
    <td><img src="screenshots/Screen4.png" width="1000"/></td>
  </tr>
  <tr>
    <td align="center"><b>Tela de Erro</b></td>
    <td align="center"><b>Tela do Servidor</b></td>
  </tr>
</table>
