# Android VPN over plain SSH

**Full article (German): [bogatyrev.de/ssh_vpn.html](https://bogatyrev.de/ssh_vpn.html)**

Sends the traffic of the whole phone through an ordinary SSH server. TCP and DNS need nothing but `sshd` on the
other side, UDP needs a small Python service.

```
apps -> TUN -> hev-socks5-tunnel -> SOCKS5 on localhost -> SSH channels -> server -> internet
```

- Several servers, a random one for every connection. If one does not answer, another one is tried.
- English, German and Russian, following the language of the phone.
- Login with password or private key. The server's host key is remembered, a changed key is refused.
- Names are resolved on the server, like `socks5h` in a browser.
- Reconnects after a change between Wi-Fi and mobile data. Meanwhile nothing bypasses the VPN.

## Download

**[ssh-vpn-android.apk](https://github.com/bogatyrev74/ssh-vpn-android/releases/latest/download/ssh-vpn-android.apk)** (4 MB, Android 8 or newer)

Android asks for permission to install apps from this source. The checksum is on the
[release page](https://github.com/bogatyrev74/ssh-vpn-android/releases/latest). The app contains no servers, add your own.
A version you built yourself has a different signature and must be removed first.

## Setup

Replace `vpn.example.com` with your own server. The commands are for Debian and Ubuntu.

**1. Log in to the server as root**

```
ssh root@vpn.example.com
```

**2. Create a user without a shell** and give it a long random password

```
adduser --shell /usr/sbin/nologin vpn
```

**3. Install the UDP service** (optional, without it only TCP and DNS work)

```
apt install -y git python3-venv
git clone https://github.com/bogatyrev74/ssh-vpn-android
ssh-vpn-android/server/install.sh
systemctl status sshvpn-udp
```

No port has to be opened in the firewall, everything goes through SSH.

**4. Enter your server in the app.** Open "Config" and tap "Add server": address, port, user `vpn` and its password.
Add as many servers as you like, a random one is used for every connection.

For several servers a text is quicker. Paste it under "Edit as text (JSON)", or import it as a file:

```
{
  "servers": [
    { "host": "vpn1.example.com", "port": 22, "user": "vpn", "password": "long-random-password" },
    { "host": "vpn2.example.com", "port": 22, "user": "vpn", "password": "another-long-password" }
  ]
}
```

**5. Tap "Connect".** Android asks once for permission to set up a VPN. Then open a page that shows your IP address. It
has to be the address of the server.

If you imported a file, delete it from the phone afterwards, it contains the passwords. Give the login only to people you trust:
it also reaches services that listen on 127.0.0.1 of the server.

## Build on Linux

Commands for Ubuntu. JDK 17 or newer is required, tested with JDK 25 on Ubuntu 26.04. Android Studio is not needed.
If you already have the SDK, set `ANDROID_HOME` and start with the second block.

```
sudo apt install openjdk-25-jdk git curl unzip

export ANDROID_HOME=~/Android/Sdk
mkdir -p $ANDROID_HOME/cmdline-tools && cd $ANDROID_HOME/cmdline-tools
curl -LO https://dl.google.com/android/repository/commandlinetools-linux-17093898_latest.zip
unzip -q commandlinetools-linux-17093898_latest.zip && mv cmdline-tools latest
export PATH=$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH

yes | sdkmanager --licenses
sdkmanager "platform-tools" "platforms;android-36" "build-tools;36.0.0" "ndk;29.0.14206865"
```

```
cd ~
git clone --recursive https://github.com/bogatyrev74/ssh-vpn-android
cd ssh-vpn-android
./gradlew testDebugUnitTest assembleDebug
```

The APK is in `app/build/outputs/apk/debug/`. Install it on a phone with USB debugging enabled:

```
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

For a signed release create
`keystore.properties` with `storeFile`, `keyAlias` and `password`.

## Tests on Linux

`./gradlew testDebugUnitTest` starts an SSH server inside the test and needs neither a phone nor a real server. It
checks data transfer, a stalled connection next to a working one, wrong logins, a changed host key, a dropped
connection, the UDP stream and the random server choice.

The UDP service has its own test, Python 3 is enough:

```
python3 server/test_relay.py
```

To try the app without a phone, use the emulator (needs KVM):

```
sdkmanager "emulator" "system-images;android-34;google_apis;x86_64"
avdmanager create avd -n vpntest -k "system-images;android-34;google_apis;x86_64" -d pixel_6
emulator -avd vpntest
```

Then install the APK with `adb` as above.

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
