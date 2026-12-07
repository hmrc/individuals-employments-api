/*
 * Copyright 2023 HM Revenue & Customs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package unit.uk.gov.hmrc.individualsemploymentsapi.connector

import izumi.reflect.Tag
import org.mockito.ArgumentMatchers.{any, any as URL}
import org.mockito.Mockito.{when, *}
import org.scalatest.matchers.must.Matchers.*
import org.scalatestplus.mockito.MockitoSugar.mock
import play.api.{Application, Configuration}
import play.api.inject.guice.GuiceApplicationBuilder
import play.api.libs.ws.{BodyWritable, WSRequest}
import play.api.mvc.RequestHeader
import play.api.test.FakeRequest
import play.api.test.Helpers.{await, defaultAwaitTimeout}
import uk.gov.hmrc.domain.Nino
import uk.gov.hmrc.http.client.{HttpClientV2, RequestBuilder, StreamHttpReads}
import uk.gov.hmrc.http.{HeaderCarrier, HttpReads, UpstreamErrorResponse}
import uk.gov.hmrc.individualsemploymentsapi.config.AppConfig
import uk.gov.hmrc.individualsemploymentsapi.connector.IntegrationPlatformConnector
import uk.gov.hmrc.individualsemploymentsapi.domain.PayFrequencyCode
import uk.gov.hmrc.individualsemploymentsapi.domain.ip.{IpAddress, IpEmployment, IpEmployments, IpPayment}
import uk.gov.hmrc.individualsemploymentsapi.util.Interval
import uk.gov.hmrc.play.bootstrap.config.ServicesConfig
import unit.uk.gov.hmrc.individualsemploymentsapi.util.{ConnectorSupport, UnitSpec, WireMockMethods}
import utils.Intervals

import java.net.URL
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.{Instant, LocalDate, LocalDateTime}
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.ExecutionContext.Implicits.global

class IntegrationPlatformConnectorSpec extends UnitSpec with ConnectorSupport with WireMockMethods with Intervals {
  override def serviceId: String = "des"

  implicit val hc: HeaderCarrier = HeaderCarrier()
  implicit val rd: RequestHeader = FakeRequest()

  protected val underTest: IntegrationPlatformConnector = app.injector.instanceOf[IntegrationPlatformConnector]

  private def createSubject(conf: (String, String), http: HttpClientV2) = {
    def fakeApplication(): Application = GuiceApplicationBuilder().configure(conf).build()
    val appConfig = fakeApplication().injector.instanceOf[AppConfig]
    val config = fakeApplication().injector.instanceOf[Configuration]
    val sc: ServicesConfig = new ServicesConfig(config)
    val subject = new IntegrationPlatformConnector(http, appConfig, sc)
    subject
  }

  private val address = IpAddress(
    line1 = Some("Acme House"),
    line2 = Some("23 Acme Street"),
    line3 = Some("Richmond"),
    line4 = Some("Surrey"),
    line5 = Some("UK"),
    postalCode = Some("AI22 9LL")
  )

  private val payments = Seq(
    IpPayment(
      paymentDate = LocalDate.parse("2016-11-28"),
      totalPayInPeriod = 100,
      weekPayNumber = None,
      monthPayNumber = Some(8)
    ),
    IpPayment(
      paymentDate = LocalDate.parse("2016-12-06"),
      totalPayInPeriod = 50,
      weekPayNumber = Some(49),
      monthPayNumber = None
    )
  )

  private val employment = IpEmployment(
    employerName = Some("Acme Inc"),
    employerAddress = Some(address),
    employerDistrictNumber = Some("123"),
    employerSchemeReference = Some("AI45678"),
    employmentStartDate = Some(LocalDate.parse("2016-01-01")),
    employmentLeavingDate = Some(LocalDate.parse("2016-06-30")),
    employmentPayFrequency = Some(PayFrequencyCode.M1),
    payments = payments
  )

  private val responseBody =
    """
              {
                "employments": [
                  {
                    "employerName":"Acme Inc",
                    "employerAddress": {
                      "line1": "Acme House",
                      "line2": "23 Acme Street",
                      "line3": "Richmond",
                      "line4": "Surrey",
                      "line5": "UK",
                      "postalCode": "AI22 9LL"
                    },
                    "employerDistrictNumber": "123",
                    "employerSchemeReference": "AI45678",
                    "employmentStartDate": "2016-01-01",
                    "employmentLeavingDate": "2016-06-30",
                    "employmentPayFrequency": "M1",
                    "payments": [
                      {
                        "paymentDate": "2016-11-28",
                        "totalPayInPeriod": 100,
                        "monthPayNumber": 8
                      },
                      {
                        "paymentDate": "2016-12-06",
                        "totalPayInPeriod": 50,
                        "weekPayNumber": 49
                      }
                    ]
                  }
                ]
              }
           """

  val employments = IpEmployments(Seq(employment))

  val stubRequestBuilder: RequestBuilder = new RequestBuilder {
    override def transform(transform: WSRequest => WSRequest): RequestBuilder = this
    override def execute[A: HttpReads](implicit ec: ExecutionContext): Future[A] =
      Future.successful(employments.asInstanceOf[A])
    override def stream[A: StreamHttpReads](implicit ec: ExecutionContext): Future[A] = ???
    override def setHeader(header: (String, String)*): RequestBuilder = this
    override def withProxy: RequestBuilder = ???
    override def withBody[B: BodyWritable: Tag](body: B)(implicit ec: ExecutionContext): RequestBuilder = this
  }

  "fetchEmployments" should {
    val nino = Nino("NA000799C")
    val fromDate = "2016-01-01"
    val toDate = "2017-03-01"
    val interval = toInterval(fromDate, toDate)

    "return the employments" in {

      when(GET, s"/individuals/nino/$nino/employments/income", queryParams = Map("from" -> fromDate, "to" -> toDate))
        .thenReturn(200, responseBody)

      val result = await(underTest.fetchEmployments(nino, interval))

      result shouldBe Seq(employment)
    }

    "invoke the DES downstream when the 6077 feature flag is disabled" in {
      val mockHttpClient = mock[HttpClientV2]
      val subject = createSubject("feature-flags.hip.api-6077" -> "false", mockHttpClient)
      val nino = Nino("JA868142A")
      val interval = Interval(LocalDateTime.now().minusDays(1), LocalDateTime.now())
      val expectedDesUrl = "http://localhost:9141/individuals/nino/" +
        "JA868142A/employments/income?from=2026-12-06&to=2026-12-07"

      org.mockito.Mockito.when(mockHttpClient.get(any[URL])(any[HeaderCarrier])).thenReturn(stubRequestBuilder)

      val result = await(subject.fetchEmployments(nino, interval))

      verify(mockHttpClient, times(1)).get(new URL(expectedDesUrl))
    }

    "invoke the HIP downstream when the 6077 feature flag is enabled" in {
      val mockHttpClient = mock[HttpClientV2]
      val subject = createSubject("feature-flags.hip.api-6077" -> "true", mockHttpClient)
      val nino = Nino("JA868142A")
      val interval = Interval(LocalDateTime.now().minusDays(1), LocalDateTime.now())
      val expectedHipUrl = "http://localhost:9140/individuals/nino/" +
        "JA868142A/employments/income?from=2026-12-06&to=2026-12-07"

      org.mockito.Mockito.when(mockHttpClient.get(any[URL])(any[HeaderCarrier])).thenReturn(stubRequestBuilder)

      val result = await(subject.fetchEmployments(nino, interval))

      verify(mockHttpClient, times(1)).get(new URL(expectedHipUrl))
    }

    "return an empty list when there is no employments" in {
      when(
        GET,
        s"/individuals/nino/$nino/employments/income",
        queryParams = Map("from" -> "2016-01-01", "to" -> "2017-03-01")
      ).thenReturn(404)

      val result = await(underTest.fetchEmployments(nino, interval))

      result shouldBe Seq.empty
    }

    "fail when Integration Platform returns an error" in {
      when(GET, s"/individuals/nino/$nino/employments/income").thenReturn(500)

      intercept[UpstreamErrorResponse] {
        await(underTest.fetchEmployments(nino, interval))
      }
    }

    "extractDesCorrelationId return header when CorrelationId is present" in {
      val request = FakeRequest().withHeaders("X-Correlation-ID" -> "188e9400-b636-4a3b-80ba-230a8c72b92a")

      val result = underTest.extractDesCorrelationId(request)

      result mustBe Seq("X-Correlation-ID" -> "188e9400-b636-4a3b-80ba-230a8c72b92a")
    }

    "extractDesCorrelationId return empty Seq when CorrelationId is missing" in {
      val request = FakeRequest()

      val result: Seq[(String, String)] = underTest.extractDesCorrelationId(request)

      result mustBe Seq.empty
    }

    "Connector should assign correct HTTP headers to DES downstream call" in {
      val headers = underTest.setDesHeaders

      (headers should contain).allOf(
        "Authorization" -> "Bearer DES_BEARER_TOKEN",
        "Environment"   -> "isit",
        "Source"        -> "MDTP"
      )
    }

    "extractCorrelationId return header when CorrelationId is present" in {
      val request = FakeRequest().withHeaders("correlationId" -> "188e9400-b636-4a3b-80ba-230a8c72b92a")

      val result: Seq[(String, String)] = underTest.extractHipCorrelationId(request)

      result mustBe Seq("correlationId" -> "188e9400-b636-4a3b-80ba-230a8c72b92a")
    }

    "extractCorrelationId return new CorrelationId when CorrelationId is missing" in {
      val request = FakeRequest()

      val result: Seq[(String, String)] = underTest.extractHipCorrelationId(request)

      result should not be Seq.empty
      result.map { case (_, b) => b shouldBe a[String] }
      result.map { case (_, b) => b.size shouldBe 36 }
    }

    "Connector should assign correct HTTP headers to HIP downstream call" in {
      val headers = underTest.setHipHeaders

      (headers should contain).allOf(
        "Authorization"         -> "Basic aGlwQ2xpZW50SWQ6aGlwQ2xpZW50U2VjcmV0",
        "X-Receipt-Date"        -> DateTimeFormatter.ISO_INSTANT.format(Instant.now().truncatedTo(ChronoUnit.SECONDS)),
        "X-Transmitting-System" -> "HIP"
      )
    }
  }
}
