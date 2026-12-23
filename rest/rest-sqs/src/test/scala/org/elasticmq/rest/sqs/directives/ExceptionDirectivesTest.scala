package org.elasticmq.rest.sqs.directives

import org.apache.pekko.http.scaladsl.model.StatusCodes
import org.apache.pekko.http.scaladsl.server.{Directives, Route}
import org.apache.pekko.http.scaladsl.testkit.ScalatestRouteTest
import org.elasticmq.rest.sqs.{AWSProtocol, SQSException}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ExceptionDirectivesTest
    extends AnyFlatSpec
    with Matchers
    with ScalatestRouteTest
    with Directives
    with RespondDirectives
    with ExceptionDirectives {

  private def failingWith(e: SQSException): Route =
    handleServerExceptions(AWSProtocol.`AWSJsonProtocol1.0`) {
      path("test") {
        throw e
      }
    }

  "handleServerExceptions" should "send the Query error code and fault in x-amzn-query-error, as SQS does" in {
    Post("/test") ~> failingWith(SQSException.nonExistentQueue) ~> check {
      status should be(StatusCodes.BadRequest)
      header("x-amzn-query-error").map(_.value) should be(Some("AWS.SimpleQueueService.NonExistentQueue;Sender"))
    }

    Post("/test") ~> failingWith(SQSException.invalidAttributeName("Foo")) ~> check {
      header("x-amzn-query-error").map(_.value) should be(Some("InvalidAttributeName;Sender"))
    }
  }

  it should "name the server as the fault of a 5xx error" in {
    Post("/test") ~> failingWith(new SQSException("InternalError", 500, "com.amazonaws.sqs#InternalError")) ~> check {
      header("x-amzn-query-error").map(_.value) should be(Some("InternalError;Receiver"))
    }
  }
}
