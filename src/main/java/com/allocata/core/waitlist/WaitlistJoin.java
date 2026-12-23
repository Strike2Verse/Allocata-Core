package com.allocata.core.waitlist;

/**
 * The result of joining a waitlist: the entry, its place in the line (1 is first), and whether
 * this request created it or the buyer was already on the list.
 */
public record WaitlistJoin(WaitlistEntry entry, long position, boolean created) {
}
