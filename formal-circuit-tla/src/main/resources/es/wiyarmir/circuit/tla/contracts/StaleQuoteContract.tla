---- MODULE StaleQuoteContract ----
\* Reusable TLA+ contract operators for quote-and-confirm flows where an external
\* price/quote stream can update while a confirmation request is in flight.

\* If an order has been confirmed (not nullVal), its quote matches the latest quote
\* currently displayed (or no order has been confirmed yet).
NoStaleConfirmation(confirmedQuote, latestQuote, nullVal) ==
  confirmedQuote = nullVal \/ confirmedQuote = latestQuote

\* While a submission is in flight, the submitted quote must match the latest quote
\* unless the UI has already invalidated or cancelled the in-flight attempt.
NoStaleInFlight(inFlight, submittedQuote, latestQuote) ==
  inFlight => submittedQuote = latestQuote
====
