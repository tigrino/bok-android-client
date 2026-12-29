package io.github.tigrino.bok.vpn;

/** Checks an imported configuration in an isolated process. */
interface ICheck {
    String check(String config, String keys, String pki);
}
