package org.elasticmq

import com.typesafe.scalalogging.LazyLogging
import org.elasticmq.FifoDeduplicationIdsHistory.DeduplicationIntervalMinutes
import org.elasticmq.actor.queue.InternalMessage
import org.elasticmq.util.NowProvider

import java.time.OffsetDateTime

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
    deduplicationIdsByCreationDate: Vector[DeduplicationIdWithCreationDate]
) extends LazyLogging {

  def addNew(message: InternalMessage): FifoDeduplicationIdsHistory = {
    message.messageDeduplicationId match {
      case Some(deduplicationId) if !messagesByDeduplicationId.contains(deduplicationId) =>
        new FifoDeduplicationIdsHistory(
          messagesByDeduplicationId + ((deduplicationId, message)),
          deduplicationIdsByCreationDate :+ DeduplicationIdWithCreationDate(deduplicationId, message.created)
        )
      case _ => this
    }
  }

  def wasRegistered(maybeDeduplicationId: Option[DeduplicationId]): Option[InternalMessage] =
    maybeDeduplicationId.flatMap(deduplicationId => messagesByDeduplicationId.get(deduplicationId))

  def cleanOutdatedMessages(nowProvider: NowProvider): FifoDeduplicationIdsHistory = {
    val now = nowProvider.now
    val idsToRemove = deduplicationIdsByCreationDate.iterator
      .takeWhile(_.creationDate.plusMinutes(DeduplicationIntervalMinutes).isBefore(now))
      .map(_.id)
      .toList

    if (idsToRemove.nonEmpty) {
      logger.debug(s"Removing messages from FIFO history store: $idsToRemove")
    }
    new FifoDeduplicationIdsHistory(
      messagesByDeduplicationId -- idsToRemove,
      deduplicationIdsByCreationDate.drop(idsToRemove.size)
    )
  }
}

object FifoDeduplicationIdsHistory {
  val DeduplicationIntervalMinutes = 5L

  private def apply(
      messagesByDeduplicationId: Map[DeduplicationId, InternalMessage],
      deduplicationIdsWithCreationDate: Vector[DeduplicationIdWithCreationDate]
  ) = new FifoDeduplicationIdsHistory(messagesByDeduplicationId, deduplicationIdsWithCreationDate)

  def newHistory(): FifoDeduplicationIdsHistory = FifoDeduplicationIdsHistory(Map.empty, Vector.empty)
}

case class DeduplicationIdWithCreationDate(id: DeduplicationId, creationDate: OffsetDateTime)
