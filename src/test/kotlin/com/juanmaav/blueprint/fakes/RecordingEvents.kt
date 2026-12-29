package com.juanmaav.blueprint.fakes

import com.juanmaav.blueprint.core.port.output.DomainEvent
import com.juanmaav.blueprint.core.port.output.Events
import java.util.concurrent.CopyOnWriteArrayList

/** Test fake of [Events]: keeps what was published and notified, delivers nothing. */
class RecordingEvents : Events {
    val published: MutableList<DomainEvent> = CopyOnWriteArrayList()
    val notified: MutableList<DomainEvent> = CopyOnWriteArrayList()

    override fun publish(event: DomainEvent) {
        published.add(event)
    }

    override fun notify(event: DomainEvent) {
        notified.add(event)
    }
}
