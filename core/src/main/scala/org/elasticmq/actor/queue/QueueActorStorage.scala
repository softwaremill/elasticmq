package org.elasticmq.actor.queue

import org.apache.pekko.actor.{ActorContext, ActorRef}
import org.apache.pekko.util.Timeout
import org.elasticmq.actor.reply._
import org.elasticmq.util.{Logging, NowProvider}
import org.elasticmq.{FifoDeduplicationIdsHistory, Limits, QueueData}

import scala.concurrent.duration.DurationInt
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success}

trait QueueActorStorage {
  def nowProvider: NowProvider

  def initialQueueData: QueueData

  def limits: Limits

  var deadLettersActorRef: Option[ActorRef]
  def copyMessagesToActorRef: Option[ActorRef]
  def moveMessagesToActorRef: Option[ActorRef]
  def queueEventListener: Option[ActorRef]

  def context: ActorContext

  implicit lazy val ec: ExecutionContext = context.dispatcher
  implicit lazy val timeout: Timeout = 5.seconds

  var queueData: QueueData = initialQueueData
  var messageQueue: MessageQueue = MessageQueue(queueData.isFifo)
  var fifoMessagesHistory: FifoDeduplicationIdsHistory = FifoDeduplicationIdsHistory.newHistory()
  val receiveRequestAttemptCache = new ReceiveRequestAttemptCache
  private var pendingNotifications: Future[Unit] = Future.successful(())
  private val notificationLifecycle = new AnyRef
  private var notificationsStopped = false

  protected def stopNotifications(): Unit = notificationLifecycle.synchronized {
    notificationsStopped = true
  }

  case class ResultWithEvents[T](result: Option[T], events: List[QueueEventWithOperationStatus] = List.empty)
      extends Logging {

    def mapResult[U](f: T => U): ResultWithEvents[U] = {
      ResultWithEvents(result.map(f), events)
    }

    def send[U](recipient: Option[ActorRef] = None): ReplyAction[U] = {
      val notificationF =
        if (events == Nil || queueEventListener.isEmpty) {
          Future.successful(())
        } else {
          val notifications = events.foldLeft(pendingNotifications.transform(_ => Success(()))) {
            (previous, nextEvent) => previous.flatMap(_ => sendNotification(nextEvent).map(_ => ()))
          }
          pendingNotifications = notifications
          notifications
        }

      val actualSender = recipient.getOrElse(context.sender())
      val replyingActor = context.self

      notificationF.onComplete {
        case Success(_) =>
          result match {
            case Some(r) =>
              logger.debug(s"Sending message $r from $replyingActor to $actualSender")
              actualSender ! r
            case None =>
          }
        case Failure(ex) => logger.error(s"Failed to notify queue event listener. The state may be inconsistent.", ex)
      }

      DoNotReply()
    }

    private def sendNotification(event: QueueEventWithOperationStatus): Future[OperationStatus] =
      notificationLifecycle.synchronized {
        if (notificationsStopped) {
          Future.failed(new IllegalStateException("Queue stopped before persistence notification"))
        } else {
          queueEventListener
            .map(_ ? event)
            .getOrElse(Future.successful(OperationUnsupported))
        }
      }
  }

  object ResultWithEvents {
    def valueWithEvents[T](result: T, events: List[QueueEventWithOperationStatus]): ResultWithEvents[T] =
      ResultWithEvents(Some(result), events)

    def onlyValue[T](result: T): ResultWithEvents[T] =
      ResultWithEvents(Some(result), List.empty)

    def onlyEvents[T](events: List[QueueEventWithOperationStatus]): ResultWithEvents[T] =
      ResultWithEvents(None, events)

    def empty[T]: ResultWithEvents[T] = ResultWithEvents(None, List.empty)
  }
}
