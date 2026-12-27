package org.elasticmq

import com.typesafe.scalalogging.LazyLogging
import org.elasticmq.FifoDeduplicationIdsHistory.DeduplicationIntervalMinutes
import org.elasticmq.actor.queue.InternalMessage
import org.elasticmq.util.NowProvider

import java.time.OffsetDateTime
import scala.annotation.tailrec

/** Contains history of used Deduplication IDs associated with incoming messages to FIFO queues
  * @param messagesByDeduplicationId
  *   contains all registered deduplication IDs with associated messages. Used as a fast access storage for lookups if
  *   given ID was already registered
  * @param deduplicationIdsByCreationDate
  *   Deduplication IDs stored together with the message creation date. Incoming IDs should be already sorted by their
  *   creation date so it is safe to assume that the list will be ordered from oldest to newest. Used for fast lookups
  *   for messages by their creation date while cleaning outdated messages
  */
case class FifoDeduplicationIdsHistory(
    messagesByDeduplicationId: Map[DeduplicationId, InternalMessage],
    deduplicationIdsByCreationDate: List[DeduplicationIdWithCreationDate]
) extends LazyLogging {

  private def expired(created: OffsetDateTime, now: OffsetDateTime): Boolean =
    !created.plusMinutes(DeduplicationIntervalMinutes).isAfter(now)

  def addNew(message: InternalMessage, nowProvider: NowProvider = new NowProvider): FifoDeduplicationIdsHistory = {
    message.messageDeduplicationId match {
      case Some(id) if wasRegistered(Some(id), nowProvider).isEmpty =>
        // A reused ID must not be evicted when cleanup reaches its old timestamp.
        val retained =
          if (messagesByDeduplicationId.contains(id)) deduplicationIdsByCreationDate.filterNot(_.id == id)
          else deduplicationIdsByCreationDate
        new FifoDeduplicationIdsHistory(
          messagesByDeduplicationId.updated(id, message),
          retained :+ DeduplicationIdWithCreationDate(id, message.created)
        )
      case _ => this
    }
  }

  def wasRegistered(
      maybeDeduplicationId: Option[DeduplicationId],
      nowProvider: NowProvider = new NowProvider
  ): Option[InternalMessage] =
    maybeDeduplicationId.flatMap(messagesByDeduplicationId.get).filterNot(m => expired(m.created, nowProvider.now))

  def cleanOutdatedMessages(nowProvider: NowProvider): FifoDeduplicationIdsHistory = {
    val now = nowProvider.now
    val (idsToRemove, notTerminatedMessages) =
      partitionMapUntil(deduplicationIdsByCreationDate)(
        map = _.id,
        cond = entry => expired(entry.creationDate, now)
      )

    if (idsToRemove.nonEmpty) {
      logger.debug(s"Removing messages from FIFO history store: $idsToRemove")
    }
    new FifoDeduplicationIdsHistory(
      messagesByDeduplicationId -- idsToRemove,
      notTerminatedMessages
    )
  }

  private def partitionMapUntil[A, B](coll: List[A])(map: A => B, cond: A => Boolean): (List[B], List[A]) = {
    @tailrec
    def go(mapppedElements: List[B], restOfTheColl: List[A]): (List[B], List[A]) = restOfTheColl match {
      case head :: tail if cond(head) => go(mapppedElements :+ map(head), tail)
      case _ :: _                     => (mapppedElements, restOfTheColl)
      case Nil                        => (mapppedElements, List.empty)
    }
    go(List.empty, coll)
  }
}

object FifoDeduplicationIdsHistory {
  val DeduplicationIntervalMinutes = 5L

  private def apply(
      messagesByDeduplicationId: Map[DeduplicationId, InternalMessage],
      deduplicationIdsWithCreationDate: List[DeduplicationIdWithCreationDate]
  ) = new FifoDeduplicationIdsHistory(messagesByDeduplicationId, deduplicationIdsWithCreationDate)

  def newHistory(): FifoDeduplicationIdsHistory = FifoDeduplicationIdsHistory(Map.empty, List.empty)
}

case class DeduplicationIdWithCreationDate(id: DeduplicationId, creationDate: OffsetDateTime)
