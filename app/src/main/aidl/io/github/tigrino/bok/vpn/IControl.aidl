package io.github.tigrino.bok.vpn;

/** Calls from the screens into the process of the VPN. All of them can block. */
interface IControl {
    String status();
    /** Why the last connection failed or ended, or null. */
    String lastError();
    /** The network that is connected or being connected, or null. */
    String currentId();
    void disconnect();
    String version();
}
