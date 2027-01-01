package com.oilij.lantvremote.session;

/**
 * Lifecycle states for an Android TV Remote Protocol v2 session.
 */
public enum ConnectionState {
    DISCONNECTED,
    DISCOVERING,
    CONNECTING_TCP,
    TLS_HANDSHAKE,
    CONFIGURING,
    READY,
    NEEDS_PAIRING
}
