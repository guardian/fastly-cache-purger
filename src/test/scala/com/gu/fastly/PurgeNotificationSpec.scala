package com.gu.fastly

import com.amazonaws.services.lambda.runtime.events.KinesisEvent
import com.amazonaws.services.sns.model.PublishRequest
import com.gu.contentapi.client.model.v1.ContentType.Article
import com.gu.crier.model.event.v1._
import com.gu.fastly.model.event.v1.{
  ContentDecachedEvent,
  EventType => DecachedEventType
}
import com.gu.thrift.serializer._
import okhttp3.{Protocol, Request, Response, ResponseBody}
import org.apache.thrift.protocol.TJSONProtocol
import org.apache.thrift.transport.TMemoryInputTransport
import org.scalatest.OneInstancePerTest
import org.scalatest.matchers.must.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.charset.StandardCharsets.UTF_8
import scala.collection.mutable.ListBuffer
import scala.jdk.CollectionConverters._

class PurgeNotificationSpec
    extends AnyWordSpec
    with Matchers
    with OneInstancePerTest {

  private val contentPath = "science/2025/jan/01/offline-purge"
  private val config = new Config(
    fastlyDotcomServiceId = "dotcom-test",
    fastlyMapiServiceId = "mapi-test",
    fastlyApiNextgenServiceId = "nextgen-test",
    fastlyDotcomApiKey = "dotcom-test-key",
    fastlyMapiApiKey = "mapi-test-key",
    decachedContentTopic = "arn:aws:sns:eu-west-1:000000000000:decached-test",
    ampFlusherPrivateKey = Array.emptyByteArray
  )

  private val fastlyApi = "https://api.fastly.com/service"
  // MD5 of the fixture path with a leading slash, with and without ".json".
  private val dotcomPurge =
    s"$fastlyApi/${config.fastlyDotcomServiceId}/purge/fd76df73796a9263d24c88154cc7f523"
  private val nextgenPurge =
    s"$fastlyApi/${config.fastlyApiNextgenServiceId}/purge/f6573b85c4cb6ae7bd4d622c088d2c41"
  private val mapiPurge =
    s"$fastlyApi/${config.fastlyMapiServiceId}/purge/Item/$contentPath"

  private val purgeRequests = ListBuffer.empty[Request]
  private val notifications = ListBuffer.empty[PublishRequest]

  "Lambda" must {
    "publish a decached update after all Fastly soft purges return 200" in {
      handleUpdate()

      checkPurgeRequests()
      notifications.size mustEqual 1
      val notification = notifications.head
      notification.getTopicArn mustEqual config.decachedContentTopic
      val pathAttribute = notification.getMessageAttributes.get("path")
      pathAttribute.getDataType mustEqual "String"
      pathAttribute.getStringValue mustEqual contentPath

      val transport =
        new TMemoryInputTransport(notification.getMessage.getBytes(UTF_8))
      val event = ContentDecachedEvent.decode(new TJSONProtocol(transport))
      event.contentPath mustEqual contentPath
      event.eventType mustEqual DecachedEventType.Update
      event.contentType mustEqual Some(Article)
    }

    "suppress the notification when one Fastly soft purge returns 202" in {
      handleUpdate(non200Purge = Some(nextgenPurge))

      checkPurgeRequests()
      notifications.toList mustEqual Nil
    }
  }

  private def handleUpdate(non200Purge: Option[String] = None): Unit = {
    val lambda = new Lambda(
      config,
      executePurge = request => {
        notifications.toList mustEqual Nil
        purgeRequests += request
        val status =
          if (non200Purge.contains(request.url.toString)) 202 else 200
        new Response.Builder()
          .request(request)
          .protocol(Protocol.HTTP_1_1)
          .code(status)
          .message("")
          .body(ResponseBody.create("{}", null))
          .build()
      },
      recordMetric = _ => (),
      publishNotification = request => { notifications += request }
    )

    val update = Event(
      payloadId = contentPath,
      eventType = EventType.Update,
      itemType = ItemType.Content,
      dateTime = 100000000L,
      payload = Some(
        EventPayload.RetrievableContent(
          RetrievableContent(
            id = contentPath,
            capiUrl = s"https://example.invalid/$contentPath",
            contentType = Some(Article)
          )
        )
      )
    )
    val record = new KinesisEvent.Record()
    record.setData(
      ThriftSerializer.serializeToBytes(update, Some(ZstdType), None)
    )
    val eventRecord = new KinesisEvent.KinesisEventRecord()
    eventRecord.setKinesis(record)
    val event = new KinesisEvent()
    event.setRecords(List(eventRecord).asJava)

    lambda.handle(event)
  }

  private def checkPurgeRequests(): Unit = {
    val expectedKeys = Map(
      dotcomPurge -> config.fastlyDotcomApiKey,
      nextgenPurge -> config.fastlyDotcomApiKey,
      mapiPurge -> config.fastlyMapiApiKey
    )
    purgeRequests.map(_.url.toString).toList.sorted mustEqual
      expectedKeys.keys.toList.sorted
    purgeRequests.foreach { request =>
      request.method mustEqual "POST"
      request.header("Fastly-Soft-Purge") mustEqual "1"
      request.header("Fastly-Key") mustEqual expectedKeys(request.url.toString)
    }
  }
}
