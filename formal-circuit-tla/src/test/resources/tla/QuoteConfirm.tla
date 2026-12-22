---- MODULE QuoteConfirm ----
EXTENDS Naturals, Sequences

VARIABLES price, submitting, done, latchedPrice, seenPrices, orderPrice

vars == <<price, submitting, done, latchedPrice, seenPrices, orderPrice>>

Prices == {100, 105}

Init ==
  /\ price = 0
  /\ submitting = FALSE
  /\ done = FALSE
  /\ latchedPrice = 0
  /\ seenPrices = {}
  /\ orderPrice = 0

EmitPrice(p) ==
  /\ price' = p
  /\ UNCHANGED <<submitting, done, latchedPrice, seenPrices, orderPrice>>

TapBuy ==
  /\ price \in Prices
  /\ ~submitting
  /\ ~done
  /\ submitting' = TRUE
  /\ latchedPrice' = price
  /\ seenPrices' = seenPrices \cup {price}
  /\ UNCHANGED <<price, done, orderPrice>>

OrderReturns ==
  /\ submitting
  /\ ~done
  /\ submitting' = FALSE
  /\ done' = TRUE
  /\ orderPrice' = latchedPrice
  /\ UNCHANGED <<price, latchedPrice, seenPrices>>

Stutter == UNCHANGED vars

Next ==
  \/ \E p \in Prices : EmitPrice(p)
  \/ TapBuy
  \/ OrderReturns
  \/ Stutter

Spec == Init /\ [][Next]_vars /\ WF_vars(OrderReturns)

OrderMatchesSeenPrice ==
  orderPrice # 0 => orderPrice \in seenPrices

SubmittingResolves ==
  submitting ~> done
====
