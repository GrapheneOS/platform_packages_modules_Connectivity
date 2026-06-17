# Thread Network Module Context

## Overview
This directory contains the **Thread network module**, which integrates the Thread networking protocol into the Android platform. It enables Android devices to act as Thread Joiners or Border Routers.

---

## Key Context & Documentation
*   **Architecture Diagram**: [docs/android-thread-arch.png](./docs/android-thread-arch.png) (Visual overview of the components and IPC).
*   **Border Router Guide**: [docs/build-an-android-border-router.md](./docs/build-an-android-border-router.md) (Instructions on building and setting up an Android Border Router).

---

## Architecture & Key Entry Points

The Thread module is packaged inside the **Tethering APEX** (`com.android.tethering`) and consists of three main layers:

1.  **Framework API (`framework/`)**:
    *   Defines public/system APIs in `android.net.thread`.
    *   **Entry Point**: `ThreadNetworkManager` is used to obtain instances of `ThreadNetworkController`, which manages the Thread interface.
2.  **System Service (`service/`)**:
    *   Runs within the System Server.
    *   `ThreadNetworkService` registers the service.
    *   `ThreadNetworkControllerService` implements the binder interface and manages the lifecycle of the native daemon, TUN interface, and routing.
3.  **Native Daemon (`ot-daemon`)**:
    *   The OpenThread stack runs in a separate native process (`ot-daemon`, source in `external/ot-br-posix`).
    *   The Java service communicates with `ot-daemon` via AIDL (`IOtDaemon.aidl`).

---

## Core Operational Rules & Principles

*   **Network Registration**: Thread is registered as a **local network** in Android's connectivity stack.
*   **Routing**: Applications do **not** need to explicitly bind to the Thread network to use it. Traffic is routed automatically via standard routing lookups if the destination is within the Thread network.
*   **Security**: Access to the Thread network is protected by the **local network permission**. Apps without this permission cannot reach the Thread network.
*   **Internet Access**: Thread leverages **NAT64** for internet egress.
*   **Coexistence**: Supports bidirectional connectivity between the Thread mesh and the infrastructure network (typically Wi-Fi or Ethernet).

---

## Critical Caveats & Gotchas

*   **System Server Crash vs. `ot-daemon` Race**:
    If the Android System Server crashes but the native `ot-daemon` remains alive, a race condition can occur. The `thread-wpan` TUN interface may remain open by `ot-daemon`, which can cause subsequent recovery attempts by the restarted System Server to fail or crash.
*   **ot-daemon Recovery**:
    `ThreadNetworkControllerService` monitors `ot-daemon` and will automatically re-initialize it if it dies, re-applying persistent settings and attempting to restore state.

---

## Debugging & Diagnostics

*   **Inspect OpenThread State**:
    ```bash
    adb shell dumpsys ot_daemon
    ```
    This dumps the internal state of the OpenThread stack.
*   **Control Thread Network**:
    ```bash
    adb shell cmd thread_network [command]
    ```
    Use this to interactively change states or trigger behaviors for testing.

---

## Testing Guidance

Always build the module before running tests (e.g., via the `build` skill).

*   **Unit Tests**:
    ```bash
    atest ThreadNetworkUnitTests
    ```
*   **Integration Tests**:
    *   Core Integration: `atest ThreadNetworkIntegrationTests`
    *   Border Router Specific: `atest ThreadBorderRouterIntegrationTests`
    *   TREL Disabled: `atest ThreadNetworkTrelDisabledTests`
*   **CTS Tests**:
    ```bash
    atest CtsThreadNetworkTestCases
    ```
