// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.nfc

import app.vauchi.contract.Command
import app.vauchi.contract.Event
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.Executor

class NfcOwnershipTest {
    private class NativeSession(
        val report: (ByteArray) -> Unit,
    ) : NfcSession {
        var closes = 0

        override fun start(apdus: List<ByteArray>) = Unit

        override fun send(apdus: List<ByteArray>) = Unit

        override fun close() {
            closes++
        }
    }

    @Test
    fun onlyTheCurrentSessionCanDeliverAcrossRandomReplacementAndCancellationQueues() =
        runBlocking<Unit> {
            checkAll(100, Arb.list(Arb.int(0..4), 1..60)) { actions ->
                val native = mutableListOf<NativeSession>()
                val pending = ArrayDeque<Runnable>()
                val observed = mutableListOf<Event>()
                val expected = mutableListOf<Event>()
                val emittedBy = mutableListOf<Int>()
                var current: Int? = null
                val runtime =
                    NfcRuntime(
                        NfcPlatform { bytes, _ -> NativeSession(bytes).also(native::add) },
                        Executor(pending::addLast),
                        observed::add,
                    )

                fun drain() {
                    emittedBy.filter { it == current }.forEach { expected.add(Event.NfcApduReceived(listOf(it.toUByte()))) }
                    emittedBy.clear()
                    while (pending.isNotEmpty()) pending.removeFirst().run()
                    assertEquals(expected, observed)
                }
                try {
                    for (action in actions) {
                        when (action) {
                            0 -> {
                                runtime.execute(Command.NfcActivate(apdus = emptyList(), payload = emptyList()))
                                current = native.lastIndex
                            }

                            1 -> {
                                runtime.execute(Command.NfcDeactivate)
                                current = null
                            }

                            2 -> {
                                native.forEachIndexed { index, session ->
                                    session.report(byteArrayOf(index.toByte()))
                                    emittedBy.add(index)
                                }
                            }

                            3 -> {
                                drain()
                            }

                            4 -> {
                                if (current != null) {
                                    runtime.execute(
                                        Command.NfcSendApdu(
                                            apdus = listOf(listOf(0x90u.toUByte(), 0u.toUByte())),
                                            data = emptyList(),
                                        ),
                                    )
                                }
                            }
                        }
                    }
                    drain()
                } finally {
                    runtime.close()
                }
                current = null
                drain()
                assertEquals(List(native.size) { 1 }, native.map { it.closes })
            }
        }
}
