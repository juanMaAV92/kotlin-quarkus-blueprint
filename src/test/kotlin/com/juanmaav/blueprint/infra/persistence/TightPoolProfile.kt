package com.juanmaav.blueprint.infra.persistence

import io.quarkus.test.junit.QuarkusTestProfile

/** A pool of 2 (one admission permit) and short timeouts, so saturation and timeouts are cheap to provoke. */
class TightPoolProfile : QuarkusTestProfile {
    override fun getConfigOverrides(): Map<String, String> =
        mapOf(
            "quarkus.datasource.jdbc.max-size" to "2",
            "quarkus.datasource.jdbc.acquisition-timeout" to "300ms",
            "quarkus.datasource.jdbc.additional-jdbc-properties.options" to "-c statement_timeout=500",
            "app.db.admission-timeout" to "200ms",
            "quarkus.transaction-manager.default-transaction-timeout" to "2s",
            "quarkus.hibernate-orm.statistics" to "true",
            // These tests provoke statement, acquisition and transaction timeouts on purpose: keep the
            // warnings Hibernate and the transaction manager write about them out of the output.
            "quarkus.log.category.\"org.hibernate.orm.jdbc.error\".level" to "OFF",
            "quarkus.log.category.\"org.hibernate.orm.jta\".level" to "ERROR",
            "quarkus.log.category.\"com.arjuna.ats.arjuna\".level" to "ERROR",
        )
}
