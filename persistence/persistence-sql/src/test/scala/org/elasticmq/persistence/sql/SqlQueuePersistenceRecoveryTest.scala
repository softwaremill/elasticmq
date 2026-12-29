package org.elasticmq.persistence.sql

import java.time.{Duration, OffsetDateTime}
import java.util.concurrent.{CountDownLatch, LinkedBlockingQueue, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import org.apache.pekko.actor.{Actor, ActorRef, ActorSystem, Props, Terminated}
import org.apache.pekko.pattern.{ask, pipe}
import org.apache.pekko.util.Timeout
import org.elasticmq._
import org.elasticmq.actor.queue._
import org.elasticmq.actor.QueueManagerActor
import org.elasticmq.msg.{CreateQueue, DeleteQueue, LookupQueue, ReceiveMessages, SendMessage}
import org.elasticmq.persistence.CreateQueueMetadata
import org.elasticmq.util.NowProvider
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.Eventually
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.time.{Millis, Seconds, Span}
import scala.collection.mutable
import scala.concurrent.Await
import scala.concurrent.duration._

class SqlQueuePersistenceRecoveryTest extends AnyFunSuite with BeforeAndAfterAll with Eventually {
  private val system = ActorSystem("sql-persistence-recovery")
  override implicit val patienceConfig: PatienceConfig = PatienceConfig(Span(5, Seconds), Span(20, Millis))
  private implicit val timeout: Timeout = Timeout(3.seconds)
  private val config = SqlQueuePersistenceConfig(
    enabled = true,
    driverClass = "org.h2.Driver",
    uri = "jdbc:h2:mem:sql-persistence-recovery;DB_CLOSE_DELAY=-1",
    pruneDataOnInit = false
  )
  private val db = new DB(config)
  new QueueRepository(db)

  private def queueData(name: String): QueueData = {
    val now = OffsetDateTime.now()
    QueueData(name, MillisVisibilityTimeout(30000), Duration.ZERO, Duration.ZERO, now, now)
  }

  private def createQueue(name: String): MessageRepository = new MessageRepository(name, db)

  private def message(id: String): InternalMessage = InternalMessage(
    id,
    mutable.Buffer.empty[String],
    0L,
    MessageContent("test-only"),
    Map.empty,
    OffsetDateTime.now(),
    0,
    NeverReceived,
    0,
    false,
    None,
    None,
    None,
    None,
    None
  )

  test("serialization failure is returned and later messages are still persisted") {
    val repo = createQueue("serialization")
    val store = system.actorOf(Props(new SqlQueuePersistenceActor(config, Nil)))
    store ! QueueEvent.QueueCreated(queueData("serialization"))
    Await.result(store ? GetAllMessages("serialization"), 4.seconds)
    val invalid = message("invalid")
    invalid.deliveryReceipts += null
    intercept[IllegalArgumentException] {
      Await.result(store ? QueueEvent.MessageAdded("serialization", invalid), 4.seconds)
    }
    assert(
      Await.result(store ? QueueEvent.MessageAdded("serialization", message("valid")), 4.seconds) == OperationSuccessful
    )
    assert(repo.findAll().map(_.id) == List("valid"))
    assert(
      Await
        .result(store ? GetAllMessages("serialization"), 4.seconds)
        .asInstanceOf[List[InternalMessage]]
        .map(_.id) == List("valid")
    )
    system.stop(store)
  }

  test("missing repository must not acknowledge a successful write") {
    val store = system.actorOf(Props(new SqlQueuePersistenceActor(config, Nil)))
    intercept[NoSuchElementException] {
      Await.result(store ? QueueEvent.MessageAdded("does-not-exist", message("lost")), 4.seconds)
    }
    system.stop(store)
  }

  test("updating a missing SQL message must not acknowledge a successful write") {
    createQueue("missing-message")
    val store = system.actorOf(Props(new SqlQueuePersistenceActor(config, Nil)))
    store ! QueueEvent.QueueCreated(queueData("missing-message"))
    Await.result(store ? GetAllMessages("missing-message"), 4.seconds)
    intercept[IllegalStateException] {
      Await.result(store ? QueueEvent.MessageUpdated("missing-message", message("absent")), 4.seconds)
    }
    system.stop(store)
  }

  test("actor restart restores repositories without restoring stale RAM messages") {
    val repo = createQueue("restart")
    repo.add(message("before"))
    val starts = new AtomicInteger()
    val store = system.actorOf(Props(new SqlQueuePersistenceActor(config, Nil) {
      override def preStart(): Unit = {
        super.preStart()
        starts.incrementAndGet()
        ()
      }
      override def receive: Receive = {
        case "restart-for-test" => throw new IllegalStateException("test-only restart")
        case event              => super.receive(event)
      }
    }))
    eventually { assert(starts.get() == 1) }
    store ! QueueEvent.QueueCreated(queueData("restart"))
    Await.result(store ? GetAllMessages("restart"), 4.seconds)
    store ! "restart-for-test"
    eventually { assert(starts.get() == 2) }
    assert(Await.result(store ? QueueEvent.MessageAdded("restart", message("after")), 4.seconds) == OperationSuccessful)
    val updated = message("after")
    updated.receiveCount = 2
    assert(Await.result(store ? QueueEvent.MessageUpdated("restart", updated), 4.seconds) == OperationSuccessful)
    assert(Await.result(store ? QueueEvent.MessageRemoved("restart", "before"), 4.seconds) == OperationSuccessful)
    val saved = repo.findAll()
    assert(saved.map(_.id) == List("after"))
    assert(saved.head.receiveCount == 2)
    system.stop(store)
  }

  private def restartableStore(baseQueues: List[CreateQueueMetadata]): (ActorRef, AtomicInteger) = {
    val starts = new AtomicInteger()
    val store = system.actorOf(Props(new SqlQueuePersistenceActor(config, baseQueues) {
      override def preStart(): Unit = {
        super.preStart()
        starts.incrementAndGet()
        ()
      }
      override def receive: Receive = {
        case "restart-for-test" => throw new IllegalStateException("test-only restart")
        case event              => super.receive(event)
      }
    }))
    eventually { assert(starts.get() == 1) }
    (store, starts)
  }

  test("a configured queue resumes persistence after the store restarts") {
    val name = "configured-restart"
    val (store, starts) = restartableStore(List(CreateQueueMetadata(name)))
    val manager = system.actorOf(Props(new QueueManagerActor(new NowProvider(), StrictSQSLimits, Some(store))))
    assert(Await.result(store ? QueueEvent.Restore(manager), 4.seconds) == Right(OperationSuccessful))
    val queue = Await.result(manager ? LookupQueue(name), 4.seconds).asInstanceOf[Option[ActorRef]].get
    Await.result(queue ? SendMessage(message("configured-before").toNewMessageData), 4.seconds)
    store ! "restart-for-test"
    eventually { assert(starts.get() == 2) }
    Await.result(queue ? SendMessage(message("configured-after").toNewMessageData), 4.seconds)
    val saved = new MessageRepository(name, db).findAll().map(_.id).toSet
    assert(saved == Set("configured-before", "configured-after"))
    assert(new QueueRepository(db).findAll().exists(_.name == name))
    assert(Await.result(manager ? LookupQueue(name), 4.seconds) == Some(queue))
    system.stop(manager)
    system.stop(store)
  }

  test("restarting the store does not resurrect a deleted configured queue") {
    val name = "configured-deleted"
    val (store, starts) = restartableStore(List(CreateQueueMetadata(name)))
    val manager = system.actorOf(Props(new QueueManagerActor(new NowProvider(), StrictSQSLimits, Some(store))))
    Await.result(store ? QueueEvent.Restore(manager), 4.seconds)
    Await.result(store ? GetAllMessages(name), 4.seconds)
    assert(new QueueRepository(db).findAll().exists(_.name == name))
    Await.result(manager ? DeleteQueue(name), 4.seconds)
    eventually { assert(!new QueueRepository(db).findAll().exists(_.name == name)) }
    store ! "restart-for-test"
    eventually { assert(starts.get() == 2) }
    assert(Await.result(manager ? LookupQueue(name), 4.seconds) == None)
    intercept[NoSuchElementException] {
      Await.result(store ? QueueEvent.MessageAdded(name, message("not-restored")), 4.seconds)
    }
    system.stop(manager)
    system.stop(store)
  }

  private case class HeldReply(recipient: ActorRef, result: Any)

  private class HoldingListener(store: ActorRef, observed: ActorRef) extends Actor {
    import context.dispatcher
    private var held: Option[HeldReply] = None

    def receive: Receive = {
      case event: QueueEvent.MessageAdded if event.message.id == "lifecycle-first" =>
        val recipient = sender()
        (store ? event).map(result => HeldReply(recipient, result)).pipeTo(self)
      case reply: HeldReply =>
        held = Some(reply)
        observed ! "first-stored"
      case "release-first" =>
        held.foreach(reply => reply.recipient ! reply.result)
        held = None
      case event: QueueEvent.MessageAdded if event.message.id == "lifecycle-second" =>
        observed ! "second-forwarded"
        store.forward(event)
      case event: QueueEvent     => store.forward(event)
      case query: GetAllMessages => store.forward(query)
    }
  }

  test("deleted queue notifications cannot populate the SQL store of a recreated queue") {
    val name = "sql-recreated"
    val store = system.actorOf(Props(new SqlQueuePersistenceActor(config, Nil)))
    val observedMessages = new LinkedBlockingQueue[String]()
    val observed = system.actorOf(Props(new Actor {
      def receive: Receive = { case value: String => val _ = observedMessages.offer(value) }
    }))
    val terminated = new CountDownLatch(1)
    val listener = system.actorOf(Props(new HoldingListener(store, observed)))
    val manager = system.actorOf(Props(new QueueManagerActor(new NowProvider(), StrictSQSLimits, Some(listener))))
    val request = CreateQueue(CreateQueueMetadata(name).toCreateQueueData)
    val queue = Await.result(manager ? request, 4.seconds).asInstanceOf[Either[ElasticMQError, ActorRef]].toOption.get
    val watcher = system.actorOf(Props(new Actor {
      context.watch(queue)
      def receive: Receive = { case Terminated(ref) if ref == queue => terminated.countDown() }
    }))
    Await.result(listener ? GetAllMessages(name), 4.seconds)
    val first = queue ? SendMessage(message("lifecycle-first").toNewMessageData)
    assert(observedMessages.poll(3, TimeUnit.SECONDS) == "first-stored")
    val second = queue ? SendMessage(message("lifecycle-second").toNewMessageData)
    assert(
      Await
        .result(queue ? org.elasticmq.msg.LookupMessage(MessageId("lifecycle-second")), 4.seconds)
        .asInstanceOf[Option[MessageData]]
        .isDefined
    )
    val deletion = manager ? DeleteQueue(name)
    val creation = manager ? request
    Await.result(deletion, 4.seconds)
    val replacement = Await.result(creation, 4.seconds).asInstanceOf[Either[ElasticMQError, ActorRef]].toOption.get
    assert(terminated.await(3, TimeUnit.SECONDS))
    assert(Await.result(listener ? GetAllMessages(name), 4.seconds) == Nil)
    listener ! "release-first"
    assert(observedMessages.poll(500, TimeUnit.MILLISECONDS) == null)
    assert(Await.result(first, 4.seconds).asInstanceOf[MessageData].id == MessageId("lifecycle-first"))
    assert(Await.ready(second, 4.seconds).value.get.isFailure)
    assert(Await.result(listener ? GetAllMessages(name), 4.seconds) == Nil)
    assert(Await.result(replacement ? ReceiveMessages(MillisVisibilityTimeout(30000), 1, None, None), 4.seconds) == Nil)
    val restored = system.actorOf(Props(new SqlQueuePersistenceActor(config, Nil)))
    val restoredManager =
      system.actorOf(Props(new QueueManagerActor(new NowProvider(), StrictSQSLimits, Some(restored))))
    Await.result(restored ? QueueEvent.Restore(restoredManager), 4.seconds)
    val restoredQueue = Await.result(restoredManager ? LookupQueue(name), 4.seconds).asInstanceOf[Option[ActorRef]].get
    assert(
      Await.result(restoredQueue ? ReceiveMessages(MillisVisibilityTimeout(30000), 1, None, None), 4.seconds) == Nil
    )
    system.stop(restoredManager)
    system.stop(restored)
    system.stop(manager)
    system.stop(listener)
    system.stop(observed)
    system.stop(watcher)
    system.stop(store)
  }

  test("pruning on startup still persists metadata for configured queues") {
    val name = "configured-pruned"
    val store = system.actorOf(
      Props(
        new SqlQueuePersistenceActor(
          config.copy(pruneDataOnInit = true),
          List(CreateQueueMetadata(name))
        )
      )
    )
    val manager = system.actorOf(Props(new QueueManagerActor(new NowProvider(), StrictSQSLimits, Some(store))))
    Await.result(store ? QueueEvent.Restore(manager), 4.seconds)
    val queue = Await.result(manager ? LookupQueue(name), 4.seconds).asInstanceOf[Option[ActorRef]].get
    Await.result(queue ? SendMessage(message("after-prune").toNewMessageData), 4.seconds)
    assert(new QueueRepository(db).findAll().exists(_.name == name))
    assert(new MessageRepository(name, db).findAll().map(_.id) == List("after-prune"))
    system.stop(manager)
    system.stop(store)
  }

  override def afterAll(): Unit = {
    try Await.result(system.terminate(), 10.seconds)
    finally super.afterAll()
  }
}
