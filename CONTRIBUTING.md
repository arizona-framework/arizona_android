# Contributing to the Arizona Android client

How to report a bug, request a feature and submit your changes is in the
[contributing guide of arizona-framework](https://github.com/arizona-framework/.github/blob/main/CONTRIBUTING.md).
This page has what is special here.

## Setup

See `.tool-versions` for the required Java and Gradle versions
(install via [mise](https://mise.jdx.dev/) or
[asdf](https://asdf-vm.com/)).

You also need the Android SDK with platform 37 (`compileSdk`). No Gradle
wrapper is committed.

```bash
git clone https://github.com/arizona-framework/arizona_android.git
cd arizona_android
make test
```

## Workflow

The end-to-end tests run against Arizona's own test server, from the Arizona
version pinned in `.arizona-version`. It needs the Erlang/OTP, rebar3 and
Node.js versions in Arizona's `.tool-versions`. `make arizona` clones it into
`_arizona`; delete that folder first to get a newer one. `ARIZONA_DIR=../arizona`
uses another checkout.

- **`make test`** -- the protocol logic, on the JVM.
- **`make build`** -- builds the sample app.
- **`make server`** -- starts the test server, in another terminal.
- **`make check-wire`** -- compares this client's codes with Arizona's
  headers. Needs `_arizona` compiled, which `make server` does.
- **`make e2e`** -- drives the examples on a running emulator or device,
  against the running server.

CI runs the tests, the wire check and the end-to-end tests.
