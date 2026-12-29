package io.github.tigrino.bok.vpn;

/** Lets the screens ask the process of the VPN. All calls can block. */
interface IControl {
    /** The status of the library. While a network is being connected, the state is "starting". */
    String status();
    /** The network that is connected or being connected, or null. */
    String currentId();
    String version();
}
