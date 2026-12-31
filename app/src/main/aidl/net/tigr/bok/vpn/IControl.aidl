package net.tigr.bok.vpn;

/** Lets the screens ask the process of the VPN. All calls can block. */
interface IControl {
    /** The status of the library. While a network is being connected, the state is "starting". */
    String status();
    /** The network that is connected or being connected, or null. */
    String currentId();
    /** The connection as it was made, see Running. */
    String running();
    /** Lets the library ask for the list of names again soon, for example after the device has slept. */
    void fetchNames();
    /** The user has chosen something else for updates of this network. */
    void updatesChanged(String id);
    /** An update that waits for a decision of the user, see UpdateQuestion, or null. It contains no secret. */
    String question();
    /** The decision about the update of the time "created", which was compared with the version of the time "present". */
    void answer(String id, String created, String present, boolean use);
    String version();
}
