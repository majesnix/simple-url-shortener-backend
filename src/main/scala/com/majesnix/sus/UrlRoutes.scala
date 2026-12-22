package com.majesnix.sus

import cats.data.NonEmptyList
import cats.effect.IO
import com.majesnix.sus.NanoId.generateId
import com.majesnix.sus.models.CreateUrlRequest
import com.majesnix.sus.models.UrlDTO
import com.majesnix.sus.models.UrlDTO.valid
import com.majesnix.sus.models.ShortenResponse
import com.majesnix.sus.persistance.UrlRepository
import io.circe.generic.auto._
import io.circe.syntax._
import org.http4s._
import org.http4s.circe._
import org.http4s.dsl.io._
import org.http4s.headers.`Cache-Control`
import org.typelevel.ci._

import java.time.OffsetDateTime

object UrlRoutes {
  private val ShortLength = 8
  private val MaxInsertAttempts = 5

  // Link-preview/prefetch bots (Slack, Discord, WhatsApp, ...) fetch a link the
  // moment it is pasted; they must not consume one-time URLs before the human does.
  private val PreviewBotPattern =
    "(?i).*(bot|crawl|spider|preview|whatsapp|facebookexternalhit|embedly|telegram).*".r

  private def isPreviewBot(req: Request[IO]): Boolean =
    req.headers
      .get(ci"User-Agent")
      .exists(h => PreviewBotPattern.matches(h.head.value))

  // Sent verbatim instead of through Uri, which could re-encode the target.
  // Anything outside visible ASCII is not a legal header value, so such links
  // are left to the web app.
  private val RedirectTarget = "(?i)https?://[\\x21-\\x7e]+".r

  private def redirectTo(url: String): Response[IO] =
    Response[IO](Status.Found).putHeaders(
      Header.Raw(ci"Location", url),
      `Cache-Control`(NonEmptyList.of(CacheDirective.`no-store`))
    )

  implicit val decoder: EntityDecoder[IO, CreateUrlRequest] =
    jsonOf[IO, CreateUrlRequest]

  private def createWithRetry(
      dao: UrlRepository,
      url: String,
      expiresAt: Option[OffsetDateTime],
      oneTime: Boolean,
      attemptsLeft: Int
  ): IO[Option[String]] =
    if (attemptsLeft <= 0) IO.pure(None)
    else
      for {
        short <- generateId(ShortLength)
        inserted <- dao.insertShortUrl(short, url, expiresAt, oneTime)
        result <-
          if (inserted) IO.pure(Some(short))
          else createWithRetry(dao, url, expiresAt, oneTime, attemptsLeft - 1)
      } yield result

  def routes(dao: UrlRepository): HttpApp[IO] =
    HttpRoutes
      .of[IO] {
        case GET -> Root / "health" =>
          Ok("OK")

        case req @ POST -> Root =>
          for {
            CreateUrlRequest(url, expiry) <- req.as[CreateUrlRequest]
            response <-
              if (!valid(url)) BadRequest("Invalid URL")
              else if (!CreateUrlRequest.validExpiry(expiry))
                BadRequest("Invalid expiry")
              else {
                val expiresAt = CreateUrlRequest.toExpiresAt(expiry)
                val oneTime = CreateUrlRequest.isOneTime(expiry)
                createWithRetry(dao, url, expiresAt, oneTime, MaxInsertAttempts)
                  .flatMap {
                    case Some(short) =>
                      Ok(ShortenResponse(short = short).asJson)
                    case None =>
                      InternalServerError(
                        "Could not generate a unique short URL"
                      )
                  }
              }
          } yield response

        // Used by the web server to redirect without loading the web app.
        // One-time links are never claimed here: mail scanners follow plain
        // redirects and would use the link up before the reader opens it. They
        // answer 404 like unknown links, and the web app resolves them.
        case (GET | HEAD) -> Root / "r" / short =>
          dao.resolveShortUrl(short, claimOneTime = false).flatMap {
            case Some(UrlDTO(url @ RedirectTarget())) =>
              IO.pure(redirectTo(url))
            case _ => NotFound()
          }

        case req @ GET -> Root / short =>
          dao
            .resolveShortUrl(short, claimOneTime = !isPreviewBot(req))
            .flatMap {
              case Some(url) => Ok(url.asJson)
              case None      => NotFound()
            }
      }
      .orNotFound
}
