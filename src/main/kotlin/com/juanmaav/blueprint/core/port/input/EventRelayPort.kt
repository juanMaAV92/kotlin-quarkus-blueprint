package com.juanmaav.blueprint.core.port.input

/** What the scheduler drives so that published events reach their handlers. */
interface EventRelayPort {
    /** Starts delivering the events that are due and returns at once, without waiting for them. */
    fun deliverDue()

    /** Deletes a bounded number of events delivered long ago and returns how many. */
    fun cleanUp(): Int
}
