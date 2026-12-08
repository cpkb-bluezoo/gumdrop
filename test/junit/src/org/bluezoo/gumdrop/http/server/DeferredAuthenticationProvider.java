/*
 * DeferredAuthenticationProvider.java
 * Copyright (C) 2026 Chris Burdess
 *
 * This file is part of gumdrop, a multipurpose Java server.
 * For more information please visit https://www.nongnu.org/gumdrop/
 *
 * gumdrop is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * gumdrop is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with gumdrop.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.bluezoo.gumdrop.http.server;

import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.auth.Realm;
import org.bluezoo.gumdrop.auth.RealmCallback;

/**
 * Basic authentication whose answer the test gives later, as a directory
 * server would.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
class DeferredAuthenticationProvider extends HttpAuthenticationProvider {

    /** An Authorization value that leads to a password check. */
    static final String CREDENTIALS = "Basic dTpw";

    private RealmCallback<Boolean> pending;

    void answer(boolean accepted) {
        pending.completed(Boolean.valueOf(accepted));
    }

    @Override
    protected String getAuthMethod() {
        return HttpAuthenticationMethods.BASIC_AUTH;
    }

    @Override
    protected String getRealmName() {
        return "test";
    }

    @Override
    protected void passwordMatch(SelectorLoop loop, String realm, String username,
            String password, RealmCallback<Boolean> callback) {
        pending = callback;
    }

    @Override
    protected void getDigestHA1(SelectorLoop loop, String realm, String username,
            RealmCallback<String> callback) {
        callback.completed(null);
    }

    @Override
    protected void validateBearerToken(SelectorLoop loop, String token,
            RealmCallback<Realm.TokenValidationResult> callback) {
        callback.completed(null);
    }

    @Override
    protected void validateOAuthToken(SelectorLoop loop, String accessToken,
            RealmCallback<Realm.TokenValidationResult> callback) {
        callback.completed(null);
    }
}
