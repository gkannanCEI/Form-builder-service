package com.formbuilder.security;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;

/**
 * The authenticated principal resolved from the JWT (<code>req.user</code> in the Express app).
 * <p>
 * Controllers receive it as a method argument: a plain <code>CurrentUser</code> parameter is the
 * equivalent of <code>authMiddleware</code> (401 when no token, 400 when invalid), an
 * <code>Optional&lt;CurrentUser&gt;</code> parameter is the equivalent of
 * <code>optionalAuthMiddleware</code> (anonymous requests are accepted).
 */
public record CurrentUser(Long id, String role) {

    public static final String REQUEST_ATTRIBUTE = CurrentUser.class.getName() + ".USER";
    public static final String INVALID_TOKEN_ATTRIBUTE = CurrentUser.class.getName() + ".INVALID_TOKEN";

    public static final String NO_TOKEN_MESSAGE = "Access denied. No token provided.";
    public static final String INVALID_TOKEN_MESSAGE = "Invalid token.";

    /** Optional authentication: empty when the request is anonymous or carries an invalid token. */
    public static Optional<CurrentUser> optional(HttpServletRequest request) {
        Object attr = request.getAttribute(REQUEST_ATTRIBUTE);
        return attr instanceof CurrentUser user ? Optional.of(user) : Optional.empty();
    }

    /** Mandatory authentication. */
    public static CurrentUser require(HttpServletRequest request) {
        Object attr = request.getAttribute(REQUEST_ATTRIBUTE);
        if (attr instanceof CurrentUser user) {
            return user;
        }
        if (request.getAttribute(INVALID_TOKEN_ATTRIBUTE) != null) {
            throw new AuthException(400, INVALID_TOKEN_MESSAGE);
        }
        throw new AuthException(401, NO_TOKEN_MESSAGE);
    }

    /** Ids are compared as strings (an owner id may be numeric or string-typed depending on origin). */
    public static boolean isOwner(Object ownerId, Object userId) {
        return String.valueOf(ownerId).equals(String.valueOf(userId));
    }

    public boolean owns(Object ownerId) {
        return isOwner(ownerId, id);
    }

    /** Authentication failure rendered as <code>{ "message": ... }</code> with the given status. */
    public static class AuthException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final int status;

        public AuthException(int status, String message) {
            super(message);
            this.status = status;
        }

        public int getStatus() {
            return status;
        }
    }
}
