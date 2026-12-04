package com.chartering.exception;

/**
 * Something this server needs is not set up, so the request cannot be served yet. Answered 503.
 *
 * <p>The caller did nothing wrong - the operator, or the person on their own settings page, has
 * something to fill in - and the message says what. That is the difference from a 400 (the
 * request was wrong), from {@link FeatureDisabledException}'s 404 (the feature is not part of
 * this deployment at all), and at the login screen from a wrong password: no password set on the
 * server is the operator's problem, and saying so is what stops it looking like a forgotten one.
 *
 * <p>Used for the outgoing mail route (no SMTP settings, no Brevo key, a key Brevo refuses), the
 * login (no account and no seed password) and the embedding index (no EMBEDDING_URL).
 */
public class NotConfiguredException extends RuntimeException {

    public NotConfiguredException(String message) {
        super(message);
    }
}
