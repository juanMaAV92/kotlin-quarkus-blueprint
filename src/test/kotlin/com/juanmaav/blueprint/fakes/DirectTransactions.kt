package com.juanmaav.blueprint.fakes

import com.juanmaav.blueprint.core.port.output.Transactions

/** Runs blocks as is — for use-case unit tests without a database. */
class DirectTransactions : Transactions {
    override fun <T> write(block: () -> T): T = block()

    override fun <T> read(block: () -> T): T = block()
}
