package com.allocata.core.api;

/**
 * The error part of a failed response: a stable code that clients can check,
 * and a short message for people.
 */
public record ApiError(String code, String message) {
}
