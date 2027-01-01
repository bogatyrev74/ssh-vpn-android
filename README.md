# Android VPN over plain SSH

**Full article (German): [bogatyrev.de/ssh_vpn.html](https://bogatyrev.de/ssh_vpn.html)**

Sends the traffic of the whole phone through an ordinary SSH server. TCP and DNS need nothing but `sshd` on the
other side, UDP needs a small Python service.

```
apps -> TUN -> hev-socks5-tunnel -> SOCKS5 on localhost -> SSH channels -> server -> internet
```

- Several servers, a random one for every connection. If one does not answer, another one is tried.
- Login with password or private key. The server's host key is remembered, a changed key is refused.
- Names are resolved on the server, like `socks5h` in a browser.
- Reconnects after a change between Wi-Fi and mobile data. Meanwhile nothing bypasses the VPN.

## Build

Needs JDK 17 or newer and the Android SDK with NDK 29.0.14206865.

```
git clone --recursive https://github.com/bogatyrev74/ssh-vpn-android
cd ssh-vpn-android
export ANDROID_HOME=~/Android/Sdk
./gradlew testDebugUnitTest assembleDebug
```

Add servers in the app or import a JSON file, see `config.example.json`. For a signed release create
`keystore.properties` with `storeFile`, `keyAlias` and `password`.

## UDP

SSH only carries streams. The app therefore packs datagrams into a stream, and `server/udp_relay.py` sends them on.
The service listens on 127.0.0.1, is reached through SSH and refuses private addresses. Install it as root on a
server with systemd and `python3-venv`:

```
server/install.sh
```

Without it the VPN still works, but only for TCP and DNS.

- UDP inside TCP stutters when packets get lost. Calls are fine on a good network, fast games are not.
- UDP port 443 (QUIC) is dropped on purpose, so browsers use TCP. Change `BLOCK_PORTS` in the service file.
- Devices in the local network cannot be reached while the VPN is on.

Tested on an Android 14 emulator with a Debian 12 server: TCP, DNS, UDP (STUN) and the change from Wi-Fi to mobile
data. Not tested: real calls, login with a private key on the device.

## License

[MIT](LICENSE) · Alexander Bogatyrev · [bogatyrev.de](https://bogatyrev.de)

Uses [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) (MIT), [sshj](https://github.com/hierynomus/sshj)
(Apache 2.0) and Bouncy Castle.
