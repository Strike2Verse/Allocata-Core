package com.allocata.core.waitlist;

import com.allocata.core.hold.SeatHold;

/**
 * Where a buyer stands on a waitlist: the entry, the place in the line (1 is first; 0 for a buyer
 * who is no longer WAITING), and, for a promoted buyer, the hold that keeps the freed seat for
 * them, or null if they have none at the moment.
 */
public record WaitlistPlace(WaitlistEntry entry, long position, SeatHold hold) {
}
