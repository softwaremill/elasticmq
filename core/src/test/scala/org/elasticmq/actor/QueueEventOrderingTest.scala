package org.elasticmq.actor

import java.time.Duration
import java.util.concurrent.{CountDownLatch, TimeUnit}
import org.apache.pekko.actor.{ActorRef, ActorSystem, Props, Status}
import org.apache.pekko.pattern.ask
import org.apache.pekko.testkit.{TestKit, TestProbe}
import org.apache.pekko.util.Timeout
import org.elasticmq._
import org.elasticmq.actor.queue._
import org.elasticmq.actor.test.DataCreationHelpers
import org.elasticmq.msg._
import org.elasticmq.util.NowProvider
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuiteLike
import scala.concurrent.Await
import scala.concurrent.duration._

class QueueEventOrderingTest
    extends TestKit(ActorSystem("queue-event-ordering"))
    with AnyFunSuiteLike
    with BeforeAndAfterAll
    with DataCreationHelpers {
  private implicit val timeout: Timeout = Timeout(3.seconds)

  private def createQueue(name: String, listener: TestProbe): (ActorRef, ActorRef) = {
    val manager = system.actorOf(Props(new QueueManagerActor(new NowProvider(), StrictSQSLimits, Some(listener.ref))))
    val result = Await.result(manager ? CreateQueue(createQueueData(name, MillisVisibilityTimeout(30000))), 4.seconds)
    val queue = result.asInstanceOf[Either[ElasticMQError, ActorRef]].toOption.get
    listener.expectMsgType[QueueEvent.QueueCreated]
    (manager, queue)
  }

  test("a waiting receive does not persist an update before the insert is acknowledged") {
    val listener = TestProbe()
    val (manager, queue) = createQueue("ordered", listener)
    val receive = queue ? ReceiveMessages(MillisVisibilityTimeout(30000), 1, Some(Duration.ofSeconds(10)), None)
    assert(Await.result(queue ? LookupMessage(MessageId("m")), 4.seconds) == None)
    val send = queue ? SendMessage(createNewMessageData("m", "test-only", Map.empty, MillisNextDelivery(0)))
    assert(listener.expectMsgType[QueueEvent.MessageAdded].message.id == "m")
    val insertSender = listener.lastSender
    val inMemory = Await.result(queue ? LookupMessage(MessageId("m")), 4.seconds).asInstanceOf[Option[MessageData]].get
    assert(inMemory.statistics.approximateReceiveCount == 1)
    listener.expectNoMessage(500.millis)
    insertSender.tell(OperationSuccessful, listener.ref)
    assert(listener.expectMsgType[QueueEvent.MessageUpdated].message.id == "m")
    assert(!receive.isCompleted)
    listener.reply(OperationSuccessful)
    assert(Await.result(send, 4.seconds).asInstanceOf[MessageData].id == MessageId("m"))
    assert(Await.result(receive, 4.seconds).asInstanceOf[List[MessageData]].map(_.id) == List(MessageId("m")))
    system.stop(manager)
  }

  test("a failed persistence event does not block later events for the queue") {
    val listener = TestProbe()
    val (manager, queue) = createQueue("after-failure", listener)
    queue.tell(SendMessage(createNewMessageData("failed", "test-only", Map.empty, MillisNextDelivery(0))), testActor)
    listener.expectMsgType[QueueEvent.MessageAdded]
    listener.reply(Status.Failure(new IllegalStateException("test-only failure")))
    val send = queue ? SendMessage(createNewMessageData("valid", "test-only", Map.empty, MillisNextDelivery(0)))
    assert(listener.expectMsgType[QueueEvent.MessageAdded].message.id == "valid")
    listener.reply(OperationSuccessful)
    assert(Await.result(send, 4.seconds).asInstanceOf[MessageData].id == MessageId("valid"))
    system.stop(manager)
  }

  test("an unacknowledged event does not block a different queue") {
    val listener = TestProbe()
    val (firstManager, first) = createQueue("first", listener)
    val (secondManager, second) = createQueue("second", listener)
    val firstSend = first ? SendMessage(createNewMessageData("first", "test-only", Map.empty, MillisNextDelivery(0)))
    listener.expectMsgType[QueueEvent.MessageAdded]
    val firstSender = listener.lastSender
    val secondSend = second ? SendMessage(createNewMessageData("second", "test-only", Map.empty, MillisNextDelivery(0)))
    assert(listener.expectMsgType[QueueEvent.MessageAdded].queueName == "second")
    listener.reply(OperationSuccessful)
    assert(Await.result(secondSend, 4.seconds).asInstanceOf[MessageData].id == MessageId("second"))
    firstSender.tell(OperationSuccessful, listener.ref)
    Await.result(firstSend, 4.seconds)
    system.stop(firstManager)
    system.stop(secondManager)
  }

  test("deleting and recreating a queue cancels notifications waiting for an acknowledgement") {
    val listener = TestProbe()
    val (manager, queue) = createQueue("reused", listener)
    watch(queue)
    val first = queue ? SendMessage(createNewMessageData("old-first", "test-only", Map.empty, MillisNextDelivery(0)))
    listener.expectMsgType[QueueEvent.MessageAdded]
    val firstSender = listener.lastSender
    val second = queue ? SendMessage(createNewMessageData("old-second", "test-only", Map.empty, MillisNextDelivery(0)))
    assert(
      Await
        .result(queue ? LookupMessage(MessageId("old-second")), 4.seconds)
        .asInstanceOf[Option[MessageData]]
        .isDefined
    )
    val deletion = manager ? DeleteQueue("reused")
    val creation = manager ? CreateQueue(createQueueData("reused", MillisVisibilityTimeout(30000)))
    Await.result(deletion, 4.seconds)
    listener.expectMsgType[QueueEvent.QueueDeleted]
    val replacement = Await.result(creation, 4.seconds).asInstanceOf[Either[ElasticMQError, ActorRef]].toOption.get
    listener.expectMsgType[QueueEvent.QueueCreated]
    expectTerminated(queue)
    assert(replacement != queue)
    firstSender.tell(OperationSuccessful, listener.ref)
    listener.expectNoMessage(500.millis)
    assert(Await.result(first, 4.seconds).asInstanceOf[MessageData].id == MessageId("old-first"))
    assert(Await.ready(second, 4.seconds).value.get.isFailure)
    assert(Await.result(replacement ? LookupMessage(MessageId("old-second")), 4.seconds) == None)
    system.stop(manager)
  }

  test("delete and same-name create wait for queue termination without blocking other queues") {
    val stopping = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val listener = TestProbe()
    val manager = system.actorOf(Props(new QueueManagerActor(new NowProvider(), StrictSQSLimits, Some(listener.ref)) {
      override protected def createQueueActor(
          np: NowProvider,
          data: QueueData,
          eventListener: Option[ActorRef]
      ): ActorRef = {
        context.actorOf(Props(new QueueActor(np, data, queueEventListener = eventListener, limits = StrictSQSLimits) {
          override def postStop(): Unit = {
            stopping.countDown()
            try release.await(5, TimeUnit.SECONDS)
            finally super.postStop()
          }
        }))
      }
    }))
    try {
      Await.result(manager ? CreateQueue(createQueueData("closing", MillisVisibilityTimeout(30000))), 4.seconds)
      listener.expectMsgType[QueueEvent.QueueCreated]
      val deletion = manager ? DeleteQueue("closing")
      assert(stopping.await(3, TimeUnit.SECONDS))
      val secondDeletion = manager ? DeleteQueue("closing")
      val creation = manager ? CreateQueue(createQueueData("closing", MillisVisibilityTimeout(30000)))
      Await.result(manager ? ListQueues(), 4.seconds)
      assert(!deletion.isCompleted && !secondDeletion.isCompleted && !creation.isCompleted)
      Await.result(manager ? CreateQueue(createQueueData("other", MillisVisibilityTimeout(30000))), 4.seconds)
      assert(listener.expectMsgType[QueueEvent.QueueCreated].queue.name == "other")
      listener.expectNoMessage(200.millis)
      release.countDown()
      Await.result(deletion, 4.seconds)
      Await.result(secondDeletion, 4.seconds)
      listener.expectMsgType[QueueEvent.QueueDeleted]
      val replacement = Await.result(creation, 4.seconds).asInstanceOf[Either[ElasticMQError, ActorRef]].toOption.get
      assert(listener.expectMsgType[QueueEvent.QueueCreated].queue.name == "closing")
      assert(Await.result(manager ? LookupQueue("closing"), 4.seconds) == Some(replacement))
    } finally {
      release.countDown()
      system.stop(manager)
    }
  }

  override def afterAll(): Unit = {
    try Await.result(system.terminate(), 10.seconds)
    finally super.afterAll()
  }
}
