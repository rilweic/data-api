package com.dataapi.controlplane.security;

import cn.dev33.satoken.stp.StpLogic;

/**
 * Isolated Sa-Token session domains preventing Portal tokens from accessing Console endpoints and vice versa.
 */
public final class SessionScopes {

    public static final StpLogic CONSOLE = new StpLogic("console");
    public static final StpLogic PORTAL = new StpLogic("portal");

    private SessionScopes() {
    }
}
