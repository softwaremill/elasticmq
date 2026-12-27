package org.elasticmq

import org.elasticmq.actor.queue.InternalMessage
import org.elasticmq.util.NowProvider
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.time.OffsetDateTime
import scala.collection.mutable

class FifoDeduplicationIdsHistoryTest extends AnyFunSuite with Matchers {

  test("Should store added deduplication IDs") {
    val history = FifoDeduplicationIdsHistory.newHistory()
    val updatedHistory = history
      .addNew(newInternalMessage(Some(DeduplicationId("1")), OffsetDateTime.now()))
      .addNew(newInternalMessage(Some(DeduplicationId("2")), OffsetDateTime.now()))
      .addNew(newInternalMessage(Some(DeduplicationId("3")), OffsetDateTime.now()))
      .addNew(newInternalMessage(Some(DeduplicationId("4")), OffsetDateTime.now()))

    updatedHistory.messagesByDeduplicationId.keys shouldBe Set(
      DeduplicationId("1"),
      DeduplicationId("2"),
      DeduplicationId("3"),
      DeduplicationId("4")
    )
    updatedHistory.deduplicationIdsByCreationDate
      .map(_.id) shouldBe List(DeduplicationId("1"), DeduplicationId("2"), DeduplicationId("3"), DeduplicationId("4"))
  }

  test("History should not override an active deduplication ID") {
    val history = FifoDeduplicationIdsHistory.newHistory()
    val OffsetDateTimeInPast = OffsetDateTime.now().minusMinutes(1)
    val updatedHistory = history
      .addNew(newInternalMessage(Some(DeduplicationId("1")), OffsetDateTimeInPast))
      .addNew(newInternalMessage(Some(DeduplicationId("1")), OffsetDateTime.now()))

    updatedHistory.messagesByDeduplicationId.keys shouldBe Set(
      DeduplicationId("1")
    )
    updatedHistory.deduplicationIdsByCreationDate shouldBe List(
      DeduplicationIdWithCreationDate(DeduplicationId("1"), OffsetDateTimeInPast)
    )
  }

  test("History should show if given deduplication ID was already used or not") {
    val history = FifoDeduplicationIdsHistory.newHistory()
    val updatedHistory = history
      .addNew(newInternalMessage(Some(DeduplicationId("1")), OffsetDateTime.now()))
      .addNew(newInternalMessage(Some(DeduplicationId("2")), OffsetDateTime.now()))
      .addNew(newInternalMessage(Some(DeduplicationId("3")), OffsetDateTime.now()))
      .addNew(newInternalMessage(Some(DeduplicationId("4")), OffsetDateTime.now()))

    updatedHistory.wasRegistered(Some(DeduplicationId("1"))) should be(defined)
    updatedHistory.wasRegistered(Some(DeduplicationId("4"))) should be(defined)
    updatedHistory.wasRegistered(Some(DeduplicationId("7"))) should not be defined
    updatedHistory.wasRegistered(None) should not be defined
  }

  private val created = OffsetDateTime.parse("2026-01-01T12:00:00Z")
  private val expiry = created.plusMinutes(5)
  private val id = Some(DeduplicationId("reused"))
  private val original = newInternalMessage(id, created)
  private val registered = FifoDeduplicationIdsHistory.newHistory().addNew(original)

  private def at(time: OffsetDateTime): NowProvider = new NowProvider {
    override def now: OffsetDateTime = time
  }

  test("Cleanup should remove an ID at exactly five minutes") {
    registered.cleanOutdatedMessages(at(expiry.minusNanos(1))) shouldBe registered
    registered.cleanOutdatedMessages(at(expiry)) shouldBe FifoDeduplicationIdsHistory.newHistory()
  }

  test("An expired ID should not suppress a message before cleanup") {
    registered.wasRegistered(id, at(expiry.minusNanos(1))) shouldBe Some(original)
    registered.wasRegistered(id, at(expiry)) shouldBe None
    registered.wasRegistered(id, at(expiry.plusNanos(1))) shouldBe None
  }

  test("Reusing an expired ID before cleanup should start a new window") {
    val replacement = newInternalMessage(id, expiry)
    val updated = registered.addNew(replacement, at(expiry)).cleanOutdatedMessages(at(expiry.plusSeconds(1)))
    updated.wasRegistered(id, at(expiry.plusSeconds(1))) shouldBe Some(replacement)
    updated.cleanOutdatedMessages(at(expiry.plusMinutes(5))) shouldBe FifoDeduplicationIdsHistory.newHistory()
  }

  test("History should erase all entries that were created 5 or more minutes ago") {
    val history = FifoDeduplicationIdsHistory.newHistory()
    val now = OffsetDateTime.now()
    val updatedHistory = history
      .addNew(newInternalMessage(Some(DeduplicationId("1")), now.minusMinutes(20)))
      .addNew(newInternalMessage(Some(DeduplicationId("2")), now.minusMinutes(10)))
      .addNew(newInternalMessage(Some(DeduplicationId("3")), now.minusMinutes(5).minusSeconds(1)))
      .addNew(newInternalMessage(Some(DeduplicationId("4")), now.minusMinutes(4).minusSeconds(59)))
      .addNew(newInternalMessage(Some(DeduplicationId("5")), now))
      .cleanOutdatedMessages(new NowProvider)

    updatedHistory.messagesByDeduplicationId.keys shouldBe Set(DeduplicationId("4"), DeduplicationId("5"))
    updatedHistory.deduplicationIdsByCreationDate shouldBe List(
      DeduplicationIdWithCreationDate(DeduplicationId("4"), now.minusMinutes(4).minusSeconds(59)),
      DeduplicationIdWithCreationDate(DeduplicationId("5"), now)
    )
  }

  test("Cleaning outdated IDs should stop at first ID which was created in last 5 minutes") {
    val history = FifoDeduplicationIdsHistory.newHistory()
    val now = OffsetDateTime.now()
    val updatedHistory = history
      .addNew(newInternalMessage(Some(DeduplicationId("1")), now.minusMinutes(20)))
      .addNew(newInternalMessage(Some(DeduplicationId("2")), now.minusMinutes(4)))
      .addNew(newInternalMessage(Some(DeduplicationId("3")), now.minusMinutes(5)))
      .addNew(newInternalMessage(Some(DeduplicationId("4")), now.minusMinutes(4).minusSeconds(59)))
      .addNew(newInternalMessage(Some(DeduplicationId("5")), now))
      .cleanOutdatedMessages(new NowProvider)

    updatedHistory.messagesByDeduplicationId.keys shouldBe Set(
      DeduplicationId("2"),
      DeduplicationId("3"),
      DeduplicationId("4"),
      DeduplicationId("5")
    )
    updatedHistory.deduplicationIdsByCreationDate shouldBe List(
      DeduplicationIdWithCreationDate(DeduplicationId("2"), now.minusMinutes(4)),
      DeduplicationIdWithCreationDate(DeduplicationId("3"), now.minusMinutes(5)),
      DeduplicationIdWithCreationDate(DeduplicationId("4"), now.minusMinutes(4).minusSeconds(59)),
      DeduplicationIdWithCreationDate(DeduplicationId("5"), now)
    )
  }

  def newInternalMessage(maybeDeduplicationId: Option[DeduplicationId], created: OffsetDateTime): InternalMessage =
    InternalMessage(
      id = "1",
      deliveryReceipts = mutable.Buffer.empty,
      nextDelivery = 100L,
      content = MessageContent(""),
      messageAttributes = Map.empty,
      created = created,
      orderIndex = 0,
      firstReceive = NeverReceived,
      receiveCount = 0,
      isFifo = true,
      messageGroupId = None,
      messageDeduplicationId = maybeDeduplicationId,
      tracingId = None,
      sequenceNumber = None,
      deadLetterSourceQueueName = None
    )

}
