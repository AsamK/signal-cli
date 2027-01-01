# signal-cli

signal-cli is a commandline interface for the [Signal messenger](https://signal.org/).
It supports registering, verifying, sending and receiving messages.
signal-cli uses a [patched libsignal-service-java](https://github.com/Turasa/libsignal-service-java),
extracted from the [Signal-Android source code](https://github.com/signalapp/Signal-Android/tree/main/lib/libsignal-service).
For a numbered account, registering requires a phone number where you can receive SMS or incoming calls.
Existing accounts without a phone number can be linked from a compatible Signal mobile app, or recovered as the primary device with the ACI and Recovery Key (see below).

signal-cli is primarily intended to be used on servers to notify admins of important events.
For this use-case, it has a daemon mode with JSON-RPC interface ([man page](https://github.com/AsamK/signal-cli/blob/master/man/signal-cli-jsonrpc.5.adoc))
and D-BUS interface ([man page](https://github.com/AsamK/signal-cli/blob/master/man/signal-cli-dbus.5.adoc)).
For the JSON-RPC interface there's also a simple [example client](https://github.com/AsamK/signal-cli/tree/master/client), written in Rust.

signal-cli needs to be kept up-to-date to keep up with Signal-Server changes.
The official Signal clients expire after two months and then the Signal-Server can make incompatible changes.
So signal-cli releases older than two months may not work correctly.

## Installation

You can [build signal-cli](#building) yourself or use
the [provided binary files](https://github.com/AsamK/signal-cli/releases/latest), which should work on Linux, macOS and
Windows. There's also a [docker image and some Linux packages](https://github.com/AsamK/signal-cli/wiki/Binary-distributions) provided by the community.

System requirements:

- at least Java Runtime Environment (JRE) 25
- native library: libsignal-client

  The native libs are bundled for x86_64 Linux (with recent enough glibc), Windows and MacOS. For other
  systems/architectures
  see: [Provide native lib for libsignal](https://github.com/AsamK/signal-cli/wiki/Provide-native-lib-for-libsignal)

### Install system-wide on Linux [ JVM build ]

See [latest version](https://github.com/AsamK/signal-cli/releases).

```sh
VERSION=$(curl -Ls -o /dev/null -w %{url_effective} https://github.com/AsamK/signal-cli/releases/latest | sed -e 's/^.*\/v//')
curl -L -O https://github.com/AsamK/signal-cli/releases/download/v"${VERSION}"/signal-cli-"${VERSION}".tar.gz
sudo tar xf signal-cli-"${VERSION}".tar.gz -C /opt
sudo ln -sf /opt/signal-cli-"${VERSION}"/bin/signal-cli /usr/local/bin/
```

### Install system-wide on Linux [ GraalVM native build ]

```sh
VERSION=$(curl -Ls -o /dev/null -w %{url_effective} https://github.com/AsamK/signal-cli/releases/latest | sed -e 's/^.*\/v//')
curl -L -O https://github.com/AsamK/signal-cli/releases/download/v"${VERSION}"/signal-cli-"${VERSION}"-Linux-native.tar.gz
sudo tar xf signal-cli-"${VERSION}"-Linux-native.tar.gz -C /opt
sudo ln -sf /opt/signal-cli /usr/local/bin/
```

You can find further instructions on the Wiki:

- [Quickstart](https://github.com/AsamK/signal-cli/wiki/Quickstart)

## Usage

For a complete usage overview please read
the [man page](https://github.com/AsamK/signal-cli/blob/master/man/signal-cli.1.adoc) and
the [wiki](https://github.com/AsamK/signal-cli/wiki).

For a numbered account, ACCOUNT is your phone number in international format and must include the country calling code. Hence it
should start with a "+" sign. (See [Wikipedia](https://en.wikipedia.org/wiki/List_of_country_calling_codes) for a list
of all country codes.)
For an account without a phone number (linked or recovered as primary), use its ACI (Account ID) instead.
See the [wiki](https://github.com/AsamK/signal-cli/wiki) for further documentation.

* Link to an existing account

  If you have an existing Signal account, with or without a phone number,
  you can link signal-cli to it with:

      signal-cli link

* Recover a numberless account as primary

  If you have a Signal Login account without a phone number and can
  unregister the Signal Android app, recover it as the primary device:

      signal-cli -a ACI register --recovery-key RECOVERY_KEY

  `ACI` is the account's ACI (Account ID), and `RECOVERY_KEY` is the
  64-character Recovery Key shown during Signal Login setup. The command
  unregisters the phone app. To keep the phone as the primary device, link
  signal-cli as a secondary device with `signal-cli link` instead. If the
  account has TOTP enabled, pass `--totp CODE` as well.

* Rotate a numberless account's Recovery Key

    `rotateRecoveryKey` is a local, primary-device-only operation. Stop the
    receiving daemon first and keep a private backup of the account directory.
    The first version does not support a PIN, MFA keys, linked devices or Signal
    Secure Backups. The backup acknowledgement is an operator assertion, not an
    automatic server-side backup check.

    ```sh
    signal-cli --output=json -a ACI rotateRecoveryKey \
      --operation-id YOUR-UNIQUE-UUID --confirm-no-backups
    ```

    The output contains the new secret. Store it privately. If the operation is
    interrupted, reuse the **same operation UUID** to resume it; do not generate
    a new UUID or roll back the account directory. See the man page for failure
    handling and the distinction between account recovery and backup encryption.

* Register a number (with SMS verification)

  Alternatively, if you don't have an existing Signal
  account, you can register one from signal-cli. Note
  that this will unregister any existing client
  associated with the same number.

      signal-cli -a ACCOUNT register

  You can register Signal using a landline number. In this case, you need to follow the procedure below:
   * Attempt an SMS verification process first (`signal-cli -a ACCOUNT register`)
     * You will get an error `400 (InvalidTransportModeException)`, this is normal
   * Wait 60 seconds
   * Attempt a voice call verification by adding the `--voice` switch and wait for the call:

     ```sh
     signal-cli -a ACCOUNT register --voice
     ```

  Registering may require solving a CAPTCHA
  challenge: [Registration with captcha](https://github.com/AsamK/signal-cli/wiki/Registration-with-captcha)

* Verify the number using the code received via SMS or voice, optionally add `--pin PIN_CODE` if you've added a pin code
  to your account

      signal-cli -a ACCOUNT verify CODE

* Send a message

     ```sh
     signal-cli -a ACCOUNT send -m "This is a message" RECIPIENT
     ```

* Send a message to a username, usernames need to be prefixed with `u:`

     ```sh
     signal-cli -a ACCOUNT send -m "This is a message" u:USERNAME.000
     ```

* Pipe the message content from another process.

      uname -a | signal-cli -a ACCOUNT send --message-from-stdin RECIPIENT

* Receive messages

      signal-cli -a ACCOUNT receive

**Hint**: The Signal protocol expects that incoming messages are regularly received (using `daemon` or `receive`
command). This is required for the encryption to work efficiently and for getting updates to groups, expiration timer
and other features.

## Storage

The password and cryptographic keys are created when registering and stored in the current user's home directory:

    $XDG_DATA_HOME/signal-cli/data/
    $HOME/.local/share/signal-cli/data/

## Building

This project uses [Gradle](https://gradle.org) for building and maintaining dependencies. If you have a recent Gradle
version installed, you can replace `./gradlew` with `gradle` in the following steps.

1. Checkout the source somewhere on your filesystem with

       git clone https://github.com/AsamK/signal-cli.git

2. Execute Gradle:

       ./gradlew build

   2a. Create shell wrapper in *build/install/signal-cli/bin*:

       ./gradlew installDist

   2b. Create tar file in *build/distributions*:

       ./gradlew distTar

   2c. Create a fat tar file in *build/libs/signal-cli-fat*:

       ./gradlew fatJar

   2d. Compile and run signal-cli:

      ```sh
      ./gradlew run --args="--help"
      ```

### JSON Schemas for the JSON-RPC mode

1. Generate [JSON Schema](https://json-schema.org/) files for all the JSON-RPC data classes (`src/main/java/org/asamk/signal/json`):

    ```sh
    ./gradlew jsonSchemas
    ```

2. The generated files can be found in the `build/generated/META-INF/schemas` folder.

### Building a native binary with GraalVM (EXPERIMENTAL)

It is possible to build a native binary with [GraalVM](https://www.graalvm.org). This is still experimental and will not
work in all situations.

1. [Install GraalVM and setup the environment](https://www.graalvm.org/docs/getting-started/#install-graalvm)
2. Execute Gradle:

       ./gradlew nativeCompile

   The binary is available at *build/native/nativeCompile/signal-cli*

## FAQ and Troubleshooting

For frequently asked questions and issues have a look at the [wiki](https://github.com/AsamK/signal-cli/wiki/FAQ).

## License

This project uses libsignal-service-java from Open Whisper Systems:

https://github.com/WhisperSystems/libsignal-service-java

Licensed under the GPLv3: https://www.gnu.org/licenses/gpl-3.0.html
