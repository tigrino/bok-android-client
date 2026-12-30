package net.tigr.bok.vpn;

/** Everything that the screens need from the library, in an isolated process. Null means missing. */
interface ICheck {
    /** Checks an imported or received configuration. */
    String check(String config, String keys, String pki);
    String enrollRequest(String name);
    String enrollOpen(String state, String reply, String knownCa);
    String inviteOpen(String invitation, boolean scanned, String password, String knownCa);
}
