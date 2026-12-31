package net.tigr.bok.vpn;

import android.os.ParcelFileDescriptor;

/** Everything that the screens need from the library, in an isolated process. Null means missing. */
interface ICheck {
    /**
     * The devices of a network, see Pipes. The input is a JSON object with the texts "config", "pki" and "names". They and the answer
     * can be too large for a normal call.
     */
    ParcelFileDescriptor names(in ParcelFileDescriptor input);

    /** Checks an imported or received configuration. */
    String check(String config, String keys, String pki);
    String enrollRequest(String name);
    String enrollOpen(String state, String reply, String knownCa);
    String inviteOpen(String invitation, boolean scanned, String password, String knownCa);
}
