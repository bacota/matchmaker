package com.vivi.matchmaker.ui

import com.vivi.matchmaker.ErrorText
import scala.concurrent.Future
import scala.concurrent.ExecutionContext.Implicits.global
import scala.scalajs.js
import scala.util.Failure
import org.scalajs.dom
import org.scalajs.dom.{AbortController, RequestInit, Response}

/** Every request the UI makes, to the API and to Cognito, with a time limit.
  *
  * `fetch` has no deadline of its own. A connection that stalls -- a phone changing networks -- leaves its request out
  * until the browser gives up, which can take minutes, and while it is out its list's `Coalescer` slot stays taken, its
  * section stays busy, and a stalled token refresh holds every API request behind it (`Auth.refreshed`). A request that
  * has not finished in [[requestTimeoutMs]] is aborted and fails as a network error would, so the paths that already
  * handle a failure free the slot, clear the busy flags and raise the banner.
  */
private[ui] object Fetching {

    /** Above the HTTP API's 30-second integration limit (`terraform/modules/api/main.tf`), so that a slow Lambda still
      * gets the gateway's own 503 or 504 with its message, and only a request that gets no answer at all is aborted.
      */
    val requestTimeoutMs: Int = 35000

    /** `fetch(url, init)`, its body read by `read`, failed with `ApiError(0, ErrorText.request.timedOut)` if the two
      * together have not finished in time.
      *
      * The body is inside the limit as well as the response, because aborting stops the body too: the timer is cleared
      * only once `read` has finished.
      */
    def withTimeout[A](url: String, init: RequestInit)(read: Response => Future[A]): Future[A] = {
        val controller = new AbortController()
        init.signal = controller.signal
        var isTimedOut = false
        val timer = js.timers.setTimeout(requestTimeoutMs.toDouble) {
            isTimedOut = true
            controller.abort()
        }
        dom.fetch(url, init).toFuture.flatMap(read).transform { outcome =>
            js.timers.clearTimeout(timer)
            // Only a failure is the abort's doing: an answer that finished as the timer fired stands.
            if (isTimedOut && outcome.isFailure) Failure(ApiError(0, ErrorText.request.timedOut)()) else outcome
        }
    }
}
