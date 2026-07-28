package com.hhh.url.shorter_url.exception;

/**
 * The caller is authenticated and may see the resource, but is not permitted to modify it.
 *
 * <p>Used only where a 403 does not leak information: shared ({@code owner_sub IS NULL}) rows are
 * visible to everyone, so refusing a write on one reveals nothing. A resource the caller may not
 * read at all raises {@link ResourceNotFoundException} instead.
 */
public class ForbiddenException extends RuntimeException {

    public ForbiddenException(String message) {
        super(message);
    }
}
