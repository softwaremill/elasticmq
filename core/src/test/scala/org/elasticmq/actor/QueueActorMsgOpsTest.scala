package org.elasticmq.actor

import org.elasticmq._
import org.elasticmq.actor.queue.InternalMessage
import org.elasticmq.actor.reply._
import org.elasticmq.actor.test.{ActorTest, DataCreationHelpers, QueueManagerForEachTest}
import org.elasticmq.msg._
import org.elasticmq.util.OffsetDateTimeUtil

import java.time.Duration

class QueueActorMsgOpsTest extends ActorTest with QueueManagerForEachTest with DataCreationHelpers {

  test("non-existent msg should not be found") {
    // Given
    val q1 = createQueueData("q1", MillisVisibilityTimeout(1L))

    for {
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)

      // When
      lookupResult <- queueActor ? LookupMessage(MessageId("xyz"))
    } yield {
      // Then
      lookupResult should be(None)
    }
  }

  test("after persisting a msg it should be found") {
    // Given
    val q1 = createQueueData("q1", MillisVisibilityTimeout(1L))
    val message =
      createNewMessageData("xyz", "123", Map(), MillisNextDelivery(123L))

    for {
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)
      _ <- queueActor ? SendMessage(message)

      // When
      lookupResult <- queueActor ? LookupMessage(MessageId("xyz"))
    } yield {
      // Then
      lookupResult.map(createNewMessageData) should be(Some(message))
    }
  }

  test("sending msg with maximum size should succeed") {
    // Given
    val maxMessageContent = "x" * 262143

    val q1 = createQueueData("q1", MillisVisibilityTimeout(1L))
    val m = createNewMessageData("xyz", maxMessageContent, Map(), MillisNextDelivery(123L))

    for {
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)
      _ <- queueActor ? SendMessage(m)

      // When
      lookupResult <- queueActor ? LookupMessage(MessageId("xyz"))
    } yield {
      // Then
      lookupResult.map(createNewMessageData) should be(Some(m))
    }
  }

  test("no undelivered msg should not be found in an empty queue") {
    // Given
    val q1 = createQueueData("q1", MillisVisibilityTimeout(1L))
    val q2 = createQueueData("q2", MillisVisibilityTimeout(2L))

    for {
      case Right(queueActor1) <- queueManagerActor ? CreateQueue(q1)
      case Right(queueActor2) <- queueManagerActor ? CreateQueue(q2)
      _ <- queueActor1 ? SendMessage(createNewMessageData("xyz", "123", Map(), MillisNextDelivery(50L)))

      // When

      lookupResult <- queueActor2 ? ReceiveMessages(DefaultVisibilityTimeout, 1, None, None)
    } yield {
      // Then
      lookupResult should be(Nil)
    }
  }

  test("undelivered msg should be found in a non-empty queue") {
    // Given
    val q1 = createQueueData("q1", MillisVisibilityTimeout(1L))
    val q2 = createQueueData("q2", MillisVisibilityTimeout(2L))
    val m = createNewMessageData("xyz", "123", Map(), MillisNextDelivery(50L))

    for {
      case Right(queueActor1) <- queueManagerActor ? CreateQueue(q1)
      case Right(queueActor2) <- queueManagerActor ? CreateQueue(q2)
      _ <- queueActor1 ? SendMessage(m)

      // When
      lookupResult <- queueActor1 ? ReceiveMessages(DefaultVisibilityTimeout, 1, None, None)
    } yield {
      // Then
      withoutDeliveryReceipt(lookupResult.headOption)
        .map(createNewMessageData) should be(Some(m.copy(nextDelivery = MillisNextDelivery(101L))))
    }
  }

  test("next delivery should be updated after receiving") {
    // Given
    val q1 = createQueueData("q1", MillisVisibilityTimeout(1L))
    val m = createNewMessageData("xyz", "123", Map(), MillisNextDelivery(50L))

    for {
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)
      _ <- queueActor ? SendMessage(m)

      // When
      _ <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 1, None, None)
      lookupResult <- queueActor ? LookupMessage(MessageId("xyz"))
    } yield {
      // Then
      withoutDeliveryReceipt(lookupResult).map(createNewMessageData) should be(
        Some(m.copy(nextDelivery = MillisNextDelivery(101L)))
      )
    }
  }

  test("receipt handle should be filled when receiving") {
    // Given
    val q1 = createQueueData("q1", MillisVisibilityTimeout(1L))

    for {
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)

      _ <- queueActor ? SendMessage(createNewMessageData("xyz", "123", Map(), MillisNextDelivery(50L)))

      // When
      lookupBeforeReceiving <- queueActor ? LookupMessage(MessageId("xyz"))
      received <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 1, None, None)
      lookupAfterReceiving <- queueActor ? LookupMessage(MessageId("xyz"))
    } yield {
      // Then
      lookupBeforeReceiving.flatMap(_.deliveryReceipt) should be(None)

      val receivedReceipt = received.flatMap(_.deliveryReceipt)
      val lookedUpReceipt = lookupAfterReceiving.flatMap(_.deliveryReceipt)

      receivedReceipt.size should be > (0)
      lookedUpReceipt should be(Symbol("defined"))

      receivedReceipt.headOption should be(lookedUpReceipt)
    }
  }

  test("receipt handle should change on subsequent receives") {
    // Given
    val q1 = createQueueData("q1", MillisVisibilityTimeout(1L))

    for {
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)
      _ <- queueActor ? SendMessage(createNewMessageData("xyz", "123", Map(), MillisNextDelivery(50L)))

      // When
      received1 <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 1, None, None)
      _ = nowProvider.mutableNowMillis.set(101L)
      received2 <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 1, None, None)
    } yield {
      // Then
      val received1Receipt = received1.flatMap(_.deliveryReceipt)
      val received2Receipt = received2.flatMap(_.deliveryReceipt)

      received1Receipt.size should be > (0)
      received2Receipt.size should be > (0)

      received1Receipt should not be (received2Receipt)
    }
  }

  test("delivered msg should not be found in a non-empty queue when it is not visible") {
    // Given
    val q1 = createQueueData("q1", MillisVisibilityTimeout(100L))

    for {
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)
      _ <- queueActor ? SendMessage(createNewMessageData("xyz", "123", Map(), MillisNextDelivery(123L)))

      // When
      receiveResult <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 1, None, None)
    } yield {
      // Then
      receiveResult should be(Nil)
    }
  }

  test("increasing next delivery of a msg") {
    // Given
    val q1 = createQueueData("q1", MillisVisibilityTimeout(1L))
    val m = createNewMessageData("xyz", "1234", Map(), MillisNextDelivery(100L))

    for {
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)
      _ <- queueActor ? SendMessage(m)
      List(mdata) <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 1, None, None)

      // When
      _ <- queueActor ? UpdateVisibilityTimeout(mdata.deliveryReceipt.get, MillisVisibilityTimeout(50L))
      lookupResult <- queueActor ? LookupMessage(MessageId("xyz"))
    } yield {
      // Then
      lookupResult.map(createNewMessageData) should be(
        Some(createNewMessageData("xyz", "1234", Map(), MillisNextDelivery(150L)))
      )
    }
  }

  test("decreasing next delivery of a msg") {
    // Given
    val q1 = createQueueData("q1", MillisVisibilityTimeout(100L)) // Initially m2 should be delivered after m1
    val m1 =
      createNewMessageData("xyz1", "1234", Map(), MillisNextDelivery(50L))
    val m2 =
      createNewMessageData("xyz2", "1234", Map(), MillisNextDelivery(100L))

    for {
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)
      _ <- queueActor ? SendMessage(m1)
      _ <- queueActor ? SendMessage(m2)

      List(_, m2data) <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 2, None, None)

      // When
      _ <- queueActor ? UpdateVisibilityTimeout(m2data.deliveryReceipt.get, MillisVisibilityTimeout(10L))
      _ = nowProvider.mutableNowMillis.set(110L)
      receiveResult <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 1, None, None)
    } yield {
      // Then
      // This should find the first msg, as it has the visibility timeout decreased.
      receiveResult.headOption.map(_.id) should be(m2.id)
    }
  }

  test("msg should be deleted") {
    // Given
    val q1 = createQueueData("q1", MillisVisibilityTimeout(1L))
    val m1 = createNewMessageData("xyz", "123", Map(), MillisNextDelivery(50L))

    for {
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)
      _ <- queueActor ? SendMessage(m1)
      List(m1data) <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 1, None, None)

      // When
      _ <- queueActor ? DeleteMessage(m1data.deliveryReceipt.get)
      lookupResult <- queueActor ? LookupMessage(MessageId("xyz"))
    } yield {
      // Then
      lookupResult should be(None)
    }
  }

  test("delete msg with invalid handle should fail") {
    // Given
    val q1 = createQueueData("q1", MillisVisibilityTimeout(1L))
    val m1 = createNewMessageData("xyz", "123", Map(), MillisNextDelivery(50L))

    for {
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)
      _ <- queueActor ? SendMessage(m1)
      List(m1data) <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 1, None, None)

      // When
      result <- queueActor ? DeleteMessage(DeliveryReceipt("0000#0000"))
      lookupResult <- queueActor ? LookupMessage(MessageId("xyz"))
    } yield {
      // Then
      result.isLeft should be(true)
      lookupResult shouldNot be(None)
    }
  }

  test("msg statistics should be updated") {
    // Given
    val q1 = createQueueData("q1", MillisVisibilityTimeout(1L))
    val m1 = createNewMessageData("xyz", "123", Map(), MillisNextDelivery(50L))

    for {
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)
      _ <- queueActor ? SendMessage(m1)

      // When
      case Some(lookupResult) <- queueActor ? LookupMessage(m1.id.get)
      List(receiveResult1) <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 1, None, None)
      _ = nowProvider.mutableNowMillis.set(110L)
      List(receiveResult2) <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 1, None, None)
    } yield {
      // Then
      lookupResult.statistics should be(MessageStatistics.empty)
      receiveResult1.statistics should be(
        MessageStatistics(OnDateTimeReceived(OffsetDateTimeUtil.ofEpochMilli(100L)), 1)
      )
      receiveResult2.statistics should be(
        MessageStatistics(OnDateTimeReceived(OffsetDateTimeUtil.ofEpochMilli(100L)), 2)
      )
    }
  }

  test("should receive at most as much messages as given") {
    // Given
    val q1 = createQueueData("q1", MillisVisibilityTimeout(1L))
    val msgs = (for { i <- 1 to 5 } yield createNewMessageData("xyz" + i, "123", Map(), MillisNextDelivery(i))).toList
    val List(m1, m2, m3, m4, m5) = msgs

    for {
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)
      _ <- queueActor ? SendMessage(m1)
      _ <- queueActor ? SendMessage(m2)
      _ <- queueActor ? SendMessage(m3)
      _ <- queueActor ? SendMessage(m4)
      _ <- queueActor ? SendMessage(m5)

      // When
      receiveResults1 <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 3, None, None)
      receiveResults2 <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 2, None, None)
    } yield {
      // Then
      receiveResults1.size should be(3)
      receiveResults2.size should be(2)

      (receiveResults1.map(_.id.id) ++ receiveResults2.map(_.id.id)) should be(msgs.map(_.id.get.id))
    }
  }

  test("should receive as much messages as possible") {
    // Given
    val q1 = createQueueData("q1", MillisVisibilityTimeout(1L))
    val msgs = (for { i <- 1 to 3 } yield createNewMessageData("xyz" + i, "123", Map(), MillisNextDelivery(i))).toList
    val List(m1, m2, m3) = msgs

    for {
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)
      _ <- queueActor ? SendMessage(m1)
      _ <- queueActor ? SendMessage(m2)
      _ <- queueActor ? SendMessage(m3)

      // When
      receiveResults <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 5, None, None)
    } yield {
      // Then
      receiveResults.size should be(3)

      receiveResults.map(_.id.id) should be(msgs.map(_.id.get.id))
    }
  }

  test("should wait for messages to be received for the specified period of time") {
    // Given
    val q1 = createQueueData("q1", MillisVisibilityTimeout(1L))
    val start = System.currentTimeMillis()

    for {
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)

      // When
      receiveResults <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 5, Some(Duration.ofMillis(500L)), None)
    } yield {
      // Then
      val end = System.currentTimeMillis()
      (end - start) should be >= (500L)

      receiveResults should be(Nil)
    }
  }

  test("should wait until messages are available") {
    // Given
    val q1 = createQueueData("q1", MillisVisibilityTimeout(1L))
    val msg =
      createNewMessageData("xyz", "123", Map(), MillisNextDelivery(200L))

    for {
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)

      // When
      receiveResultsFuture = queueActor ? ReceiveMessages(
        DefaultVisibilityTimeout,
        5,
        Some(Duration.ofMillis(1000L)),
        None
      )
      _ <- {
        Thread.sleep(500); nowProvider.mutableNowMillis.set(200L)
        queueActor ? SendMessage(msg)
      }

      receiveResults <- receiveResultsFuture
    } yield {
      // Then
      receiveResults.size should be(1)
      receiveResults.map(_.id) should be(msg.id.toList)
    }
  }

  test("multiple futures should wait until messages are available, and receive the message only once") {
    // Given
    val q1 = createQueueData("q1", MillisVisibilityTimeout(1L))
    val msg = createNewMessageData("xyz", "123", Map(), MillisNextDelivery(100))
    val start = System.currentTimeMillis()

    for {
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)

      // When
      receiveResults1Future = queueActor ? ReceiveMessages(
        DefaultVisibilityTimeout,
        5,
        Some(Duration.ofMillis(1000L)),
        None
      )
      receiveResults2Future = queueActor ? ReceiveMessages(
        DefaultVisibilityTimeout,
        5,
        Some(Duration.ofMillis(1000L)),
        None
      )

      _ <- { Thread.sleep(500); queueActor ? SendMessage(msg) }

      receiveResults1 <- receiveResults1Future
      receiveResults2 <- receiveResults2Future
    } yield {
      // Then
      val end = System.currentTimeMillis()
      (end - start) should be >= (1000L) // no reply for one of the futures

      Set(receiveResults1.size, receiveResults2.size) should be(Set(0, 1))
      (receiveResults1 ++ receiveResults2).map(_.id) should be(msg.id.toList)
    }
  }

  test("multiple futures should wait until messages are available, and receive all sent messages") {
    // Given
    val q1 = createQueueData("q1", MillisVisibilityTimeout(1L))
    val msg1 =
      createNewMessageData("xyz1", "123a", Map(), MillisNextDelivery(100))
    val msg2 =
      createNewMessageData("xyz2", "123b", Map(), MillisNextDelivery(100))

    for {
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)

      // When
      receiveResults1Future = queueActor ? ReceiveMessages(
        DefaultVisibilityTimeout,
        5,
        Some(Duration.ofMillis(1000L)),
        None
      )
      receiveResults2Future = queueActor ? ReceiveMessages(
        DefaultVisibilityTimeout,
        5,
        Some(Duration.ofMillis(1000L)),
        None
      )
      receiveResults3Future = queueActor ? ReceiveMessages(
        DefaultVisibilityTimeout,
        5,
        Some(Duration.ofMillis(1000L)),
        None
      )

      _ <- {
        Thread.sleep(500); queueActor ? SendMessage(msg1)
        queueActor ? SendMessage(msg2)
      }

      receiveResults1 <- receiveResults1Future
      receiveResults2 <- receiveResults2Future
      receiveResults3 <- receiveResults3Future
    } yield {
      // Then
      List(receiveResults1.size, receiveResults2.size, receiveResults3.size).sum should be(2)
      (receiveResults1 ++ receiveResults2 ++ receiveResults3)
        .map(_.id)
        .toSet should be((msg1.id.toList ++ msg2.id.toList).toSet)
    }
  }

  test("should send unprocessed messages to dead letters queue and delete from original") {
    // Given
    val deadLettersQueueName = "dlq1"
    val m1ID = "xyz"
    val dlq1 =
      createQueueData(deadLettersQueueName, MillisVisibilityTimeout(1L), None)

    val q1 =
      createQueueData("q1", MillisVisibilityTimeout(1L), Some(DeadLettersQueueData(deadLettersQueueName, 1)))
    val m1 = createNewMessageData(m1ID, "123", Map(), MillisNextDelivery(100))

    for {
      case Right(deadLettersQueueActor) <- queueManagerActor ? CreateQueue(dlq1)
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)
      _ <- queueActor ? SendMessage(m1)

      // When
      receiveResults <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 5, None, None)
      _ = nowProvider.mutableNowMillis.set(1000L)
      receiveResultsEmpty <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 5, None, None)
      receiveResultsDeadLettersQueue <- deadLettersQueueActor ? ReceiveMessages(DefaultVisibilityTimeout, 5, None, None)
    } yield {
      // Then
      receiveResults.size should be(1)
      receiveResultsEmpty.size should be(0)
      receiveResultsDeadLettersQueue.size should be(1)

      receiveResults.head.id.id should be(m1ID)
      receiveResultsDeadLettersQueue.head.id.id should be(m1ID)
    }
  }

  test(
    "should send unprocessed messages to dead letters queue and delete from original when dlq is added after creation"
  ) {
    // Given
    val deadLettersQueueName = "dlq11"
    val m1ID = "xyz"
    val dlq1 =
      createQueueData(deadLettersQueueName, MillisVisibilityTimeout(1L), None)

    val q1 =
      createQueueData("q11", MillisVisibilityTimeout(1L))
    val m1 = createNewMessageData(m1ID, "123", Map(), MillisNextDelivery(100))

    for {
      case Right(deadLettersQueueActor) <- queueManagerActor ? CreateQueue(dlq1)
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)
      _ <- queueActor ? UpdateQueueDeadLettersQueue(
        Some(DeadLettersQueueData(deadLettersQueueName, 1)),
        Some(deadLettersQueueActor)
      )
      _ <- queueActor ? SendMessage(m1)

      // When
      receiveResults <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 5, None, None)
      _ = nowProvider.mutableNowMillis.set(1000L)
      receiveResultsEmpty <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 5, None, None)
      receiveResultsDeadLettersQueue <- deadLettersQueueActor ? ReceiveMessages(DefaultVisibilityTimeout, 5, None, None)
    } yield {
      // Then
      receiveResults.size should be(1)
      receiveResultsEmpty.size should be(0)
      receiveResultsDeadLettersQueue.size should be(1)

      receiveResults.head.id.id should be(m1ID)
      receiveResultsDeadLettersQueue.head.id.id should be(m1ID)
    }
  }

  test("should move messages to move-to queue when configured") {
    // Given
    val redirectToQueue = createQueueData("redirectTo", MillisVisibilityTimeout(1L))
    val q1 = createQueueData("queue1", MillisVisibilityTimeout(1L), moveMessagesToQueue = Some("redirectTo"))
    val m1ID = "xyz"
    val m1 = createNewMessageData(m1ID, "123", Map(), MillisNextDelivery(100))

    for {
      case Right(redirectToActor) <- queueManagerActor ? CreateQueue(redirectToQueue)
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)

      // When
      sendAck <- queueActor ? SendMessage(m1)
      _ = nowProvider.mutableNowMillis.set(1000L)
      receiveResultsOriginal <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 5, None, None)
      receiveResultsMoved <- redirectToActor ? ReceiveMessages(DefaultVisibilityTimeout, 5, None, None)
    } yield {
      // Then
      sendAck.id should be(MessageId(m1ID))
      receiveResultsOriginal.size should be(0)
      receiveResultsMoved.map(_.id) should be(List(MessageId(m1ID)))
    }
  }

  test("should copy messages to copy-to queue when configured") {
    // Given
    val copyToQueue = createQueueData("copyTo", MillisVisibilityTimeout(1L))
    val q1 = createQueueData("queue1", MillisVisibilityTimeout(1L), copyMessagesToQueue = Some("copyTo"))
    val m1ID = "xyz"
    val m1 = createNewMessageData(m1ID, "123", Map(), MillisNextDelivery(100))

    for {
      case Right(copyToActor) <- queueManagerActor ? CreateQueue(copyToQueue)
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)

      // When
      _ <- queueActor ? SendMessage(m1)
      _ = nowProvider.mutableNowMillis.set(1000L)
      resultsOriginal <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 5, None, None)
      resultsCopied <- copyToActor ? ReceiveMessages(DefaultVisibilityTimeout, 5, Some(Duration.ofMillis(500)), None)
    } yield {
      // Then
      resultsOriginal.map(_.id) should be(List(MessageId(m1ID)))
      resultsCopied.map(_.id) should be(List(MessageId(m1ID)))
    }
  }

  test("restored FIFO messages should keep the message group blocked while a message is in flight") {
    // Given: messages as a persistence layer restores them (without the FIFO flag and order index), where A1 is in
    // flight (next delivery in the future) and A2, A3 share A1's creation time
    val q1 = createQueueData("q1.fifo", MillisVisibilityTimeout(1L), isFifo = true)

    def restored(id: String, created: Long, sequenceNumber: Long, nextDelivery: Long, receiveCount: Int) =
      InternalMessage(
        id,
        scala.collection.mutable.Buffer.empty,
        nextDelivery,
        MessageContent(id),
        Map.empty,
        OffsetDateTimeUtil.ofEpochMilli(created),
        orderIndex = 0,
        if (receiveCount > 0) OnDateTimeReceived(OffsetDateTimeUtil.ofEpochMilli(created)) else NeverReceived,
        receiveCount,
        isFifo = false,
        Some("A"),
        Some(DeduplicationId(id)),
        None,
        Some(sequenceNumber.toString),
        None
      )

    val messages = List(
      restored("A3", created = 50L, sequenceNumber = 2L, nextDelivery = 50L, receiveCount = 0),
      restored("A2", created = 50L, sequenceNumber = 1L, nextDelivery = 50L, receiveCount = 0),
      restored("A1", created = 50L, sequenceNumber = 0L, nextDelivery = 10000L, receiveCount = 1)
    )

    for {
      case Right(queueActor) <- queueManagerActor ? CreateQueue(q1)
      _ <- queueActor ? RestoreMessages(messages)

      // When
      whileInFlight <- queueActor ? ReceiveMessages(DefaultVisibilityTimeout, 10, None, None)
      _ = nowProvider.mutableNowMillis.set(10000L)
      afterVisibilityTimeout <- queueActor ? ReceiveMessages(MillisVisibilityTimeout(1000L), 10, None, None)
    } yield {
      // Then
      whileInFlight should be(empty)
      afterVisibilityTimeout.map(_.id.id) should be(List("A1", "A2", "A3"))
    }
  }

  def withoutDeliveryReceipt(messageOpt: Option[MessageData]) = {
    messageOpt.map(_.copy(deliveryReceipt = None))
  }
}
