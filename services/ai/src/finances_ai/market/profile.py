"""What a source says about one symbol besides its price (M7, D-18).

Alpaca first. Three of its addresses, each sent the symbol and nothing about who holds it:

  asset details      GET {trading host}/v2/assets/{symbol}
                     https://docs.alpaca.markets/reference/get-v2-assets-symbol_or_asset_id
  dividends, splits  GET {data host}/v1/corporate-actions
                     https://docs.alpaca.markets/reference/corporateactions-1
  news               GET {data host}/v1beta1/news
                     https://docs.alpaca.markets/reference/news-3

Its documentation has no address for fundamentals (earnings, P/E, market value). It says of news and
corporate actions that a 403 means "the subscription does not cover the requested data", and names
no plan. So a 403 there is an answer of its own, ``not_in_plan``, and neither a no nor a failure.

A mutual fund is not an Alpaca asset. Tiingo is asked for those when the caller says one of its
requests may be spent: a name and a description, and the payouts its price rows carry.

Written from the documentation, not from live answers. Anything it does not describe is "could not
ask".
"""

from __future__ import annotations

import json
import re
from datetime import UTC, date, datetime, timedelta
from decimal import Decimal
from typing import Protocol
from urllib.parse import quote, urlsplit

import httpx

from finances_ai.market.closes import CloseSource
from finances_ai.market.provider import (
    ALPACA_DATA_URL,
    NEW_YORK,
    AlpacaProvider,
    FakeProvider,
    MarketDataError,
    is_crypto,
    provider_from_env,
)
from finances_ai.symbol_models import (
    Dividend,
    Headline,
    ShareSplit,
    SymbolAbout,
    SymbolActions,
    SymbolNews,
)

# Asset details are on the trading host. The paper one answers the free account's keys, and reading
# an asset there places nothing.
ALPACA_ASSETS_URL = "https://paper-api.alpaca.markets"
ACTIONS_BACK = timedelta(days=5 * 365)
# Its dates are of the day an action is processed, which for a dividend is about when it is paid,
# weeks after the day a buyer stops getting it. Up to today alone would miss one still to come.
ACTIONS_AHEAD = timedelta(days=90)
NEWS_BACK = timedelta(days=30)
HEADLINES = 10


class NotInPlan(RuntimeError):
    """The account's plan does not cover what was asked for."""


class BadRequest(MarketDataError):
    """The source did not take the question as it was put."""


class NotCarried(RuntimeError):
    """The source answered, and does not have the symbol."""


class Profile(Protocol):
    name: str

    def about(self, symbol: str) -> SymbolAbout: ...

    def actions(self, symbol: str, since: date) -> SymbolActions: ...

    def dividends(self, symbol: str, since: date) -> SymbolActions: ...

    def news(self, symbol: str, since: date) -> SymbolNews: ...


class AlpacaProfile:
    name = "alpaca"

    def __init__(
        self,
        key: str,
        secret: str,
        data_url: str = ALPACA_DATA_URL,
        assets_url: str = ALPACA_ASSETS_URL,
        transport: httpx.BaseTransport | None = None,
    ) -> None:
        self._data_url = data_url
        self._assets_url = assets_url
        self._client = httpx.Client(
            headers={"APCA-API-KEY-ID": key, "APCA-API-SECRET-KEY": secret},
            timeout=8.0,
            transport=transport,
        )

    def about(self, symbol: str) -> SymbolAbout:
        # A pair's slash is part of its name and not of the address.
        response = self._get(f"{self._assets_url}/v2/assets/{quote(symbol, safe='')}", {})
        if response.status_code == 404:
            raise NotCarried
        if response.status_code == 403:
            # Not a data address, so its 403 is about the key and not about a data plan.
            raise MarketDataError("Alpaca refused the API key")
        body = _read(response)
        if not _text(body.get("symbol")):
            raise MarketDataError("Alpaca answered something that is not an asset")
        return SymbolAbout(
            symbol=symbol,
            outcome="found",
            source=self.name,
            name=_text(body.get("name")),
            exchange=_text(body.get("exchange")),
            asset_class=_text(body.get("class")),
            status=_text(body.get("status")),
            tradable=_flag(body.get("tradable")),
            fractionable=_flag(body.get("fractionable")),
        )

    def actions(self, symbol: str, since: date) -> SymbolActions:
        # Both dates default to today, so both are sent.
        today = datetime.now(NEW_YORK).date()
        try:
            body = self._actions_to(symbol, since, today + ACTIONS_AHEAD)
        except BadRequest:
            # Its documentation does not say a day still to come may be asked for.
            body = self._actions_to(symbol, since, today)
        kinds = body.get("corporate_actions")
        if not isinstance(kinds, dict):
            raise MarketDataError("Alpaca answered without a list of dividends and splits")
        dividends = [_dividend(raw) for raw in _rows(kinds, "cash_dividends")]
        splits = [
            _split(raw)
            for kind in ("forward_splits", "reverse_splits")
            for raw in _rows(kinds, kind)
        ]
        return _actions(symbol, self.name, since, dividends, splits)

    def _actions_to(self, symbol: str, since: date, end: date) -> dict:
        return self._data(
            "/v1/corporate-actions",
            {
                "symbols": symbol,
                "types": "cash_dividend,forward_split,reverse_split",
                "start": since.isoformat(),
                "end": end.isoformat(),
                "limit": 1000,
                "sort": "desc",
            },
            symbol,
        )

    def dividends(self, symbol: str, since: date) -> SymbolActions:
        return self.actions(symbol, since)

    def news(self, symbol: str, since: date) -> SymbolNews:
        # Its start defaults to today. A pair is written without its slash here.
        body = self._data(
            "/v1beta1/news",
            {
                "symbols": symbol.replace("/", ""),
                "start": since.isoformat(),
                "limit": HEADLINES,
                "sort": "desc",
                "include_content": "false",
            },
            symbol,
        )
        rows = body.get("news")
        if not isinstance(rows, list):
            raise MarketDataError("Alpaca answered without a list of articles")
        articles = [a for a in map(_headline, rows) if a is not None]
        if rows and not articles:
            raise MarketDataError("Alpaca sent news that could not be read")
        articles.sort(key=lambda a: a.at, reverse=True)
        return SymbolNews(
            symbol=symbol,
            outcome="found" if articles else "nothing_in_range",
            source=self.name,
            since=since,
            articles=articles,
        )

    def _data(self, path: str, params: dict[str, str | int], symbol: str) -> dict:
        response = self._get(f"{self._data_url}{path}", params)
        if response.status_code == 403:
            raise NotInPlan
        if AlpacaProvider._invalid(response, [symbol]):
            raise NotCarried
        return _read(response)

    def _get(self, url: str, params: dict[str, str | int]) -> httpx.Response:
        try:
            return self._client.get(url, params=params)
        except httpx.HTTPError as exc:
            raise MarketDataError(f"Alpaca could not be reached ({type(exc).__name__})") from exc


def _read(response: httpx.Response) -> dict:
    if response.status_code == 401:
        raise MarketDataError("Alpaca refused the API key")
    if response.status_code == 429:
        raise MarketDataError("Alpaca's request limit is used up for now")
    if response.status_code == 400:
        raise BadRequest("Alpaca answered 400")
    if response.status_code >= 400:
        raise MarketDataError(f"Alpaca answered {response.status_code}")
    try:
        # Straight to Decimal. response.json() would read a dividend as a float first.
        body = json.loads(response.text, parse_float=Decimal)
    except ValueError as exc:
        raise MarketDataError("Alpaca answered something that could not be read") from exc
    if not isinstance(body, dict):
        raise MarketDataError("Alpaca answered something that could not be read")
    return body


def _rows(kinds: dict, kind: str) -> list:
    rows = kinds.get(kind)
    if rows is None:
        return []
    if not isinstance(rows, list):
        raise MarketDataError("Alpaca answered without a list of dividends and splits")
    return rows


def _dividend(raw: object) -> Dividend:
    if not isinstance(raw, dict):
        raise _malformed()
    payable = raw.get("payable_date")
    return Dividend(
        ex_date=_day(raw.get("ex_date")),
        amount=_positive(raw.get("rate")),
        payable_date=_day(payable) if payable else None,
        special=raw.get("special") is True,
    )


def _split(raw: object) -> ShareSplit:
    if not isinstance(raw, dict):
        raise _malformed()
    return ShareSplit(
        ex_date=_day(raw.get("ex_date")),
        old_shares=_positive(raw.get("old_rate")),
        new_shares=_positive(raw.get("new_rate")),
    )


def _headline(raw: object) -> Headline | None:
    """One article, or None when it has no headline or no time to put beside it."""
    if not isinstance(raw, dict):
        return None
    headline = _text(raw.get("headline"))
    try:
        at = datetime.fromisoformat(str(raw.get("created_at")).replace("Z", "+00:00"))
    except ValueError:
        return None
    if headline is None or at.tzinfo is None:
        return None
    return Headline(
        headline=headline, source=_text(raw.get("source")), at=at, url=_link(raw.get("url"))
    )


def _link(value: object) -> str | None:
    """A web address, or nothing: this becomes a link somebody clicks."""
    text = _text(value)
    if text is None:
        return None
    try:
        parts = urlsplit(text)
    except ValueError:
        return None
    return text if parts.scheme in ("http", "https") and parts.netloc else None


def _malformed() -> MarketDataError:
    return MarketDataError("Alpaca sent a dividend or a split that could not be read")


def _day(value: object) -> date:
    try:
        return date.fromisoformat(str(value)[:10])
    except ValueError as exc:
        raise _malformed() from exc


def _positive(value: object) -> Decimal:
    if isinstance(value, bool) or not isinstance(value, int | Decimal) or not value > 0:
        raise _malformed()
    return Decimal(value)


def _text(value: object) -> str | None:
    return value.strip() or None if isinstance(value, str) else None


def _flag(value: object) -> bool | None:
    return value if isinstance(value, bool) else None


def _actions(
    symbol: str, source: str, since: date, dividends: list[Dividend], splits: list[ShareSplit]
) -> SymbolActions:
    return SymbolActions(
        symbol=symbol,
        outcome="found" if dividends or splits else "nothing_in_range",
        source=source,
        since=since,
        dividends=sorted(dividends, key=lambda d: d.ex_date, reverse=True),
        splits=sorted(splits, key=lambda s: s.ex_date, reverse=True),
    )


def third_friday(year: int, month: int) -> date:
    first = date(year, month, 1)
    return first + timedelta(days=(4 - first.weekday()) % 7 + 14)


class FakeProfile:
    """Made-up answers for a stack with no vendor. Every one says ``fake``, and so do the words."""

    name = "fake"

    def about(self, symbol: str) -> SymbolAbout:
        self._has(symbol)
        crypto = is_crypto(symbol)
        return SymbolAbout(
            symbol=symbol,
            outcome="found",
            source=self.name,
            name=f"{symbol} (made-up name)",
            exchange="CRYPTO" if crypto else "NYSE",
            asset_class="crypto" if crypto else "us_equity",
            status="active",
            tradable=True,
            fractionable=True,
        )

    def actions(self, symbol: str, since: date) -> SymbolActions:
        self._has(symbol)
        name, split_on, factor = FakeProvider.SPLITS
        splits = [ShareSplit(ex_date=split_on, old_shares=1, new_shares=factor)]
        today = datetime.now(NEW_YORK).date()
        return _actions(
            symbol,
            self.name,
            since,
            [
                Dividend(
                    ex_date=today - timedelta(days=back),
                    amount=Decimal("0.25"),
                    payable_date=today - timedelta(days=back - 14),
                )
                for back in (30, 121, 212)
            ],
            splits if symbol == name else [],
        )

    def dividends(self, symbol: str, since: date) -> SymbolActions:
        """A quarter of a dollar on the third Friday of each March, June, September and December."""
        self._has(symbol)
        today = datetime.now(NEW_YORK).date()
        fridays = [
            third_friday(year, month)
            for year in range(since.year, today.year + 1)
            for month in (3, 6, 9, 12)
        ]
        paid = [
            Dividend(ex_date=day, amount=Decimal("0.25"))
            for day in fridays
            if since <= day <= today
        ]
        return _actions(symbol, self.name, since, paid, [])

    def news(self, symbol: str, since: date) -> SymbolNews:
        self._has(symbol)
        return SymbolNews(
            symbol=symbol,
            outcome="found",
            source=self.name,
            since=since,
            articles=[
                Headline(
                    headline=f"A made-up headline about {symbol}",
                    source=self.name,
                    at=datetime.now(UTC) - timedelta(hours=3),
                )
            ],
        )

    @staticmethod
    def _has(symbol: str) -> None:
        # The same symbols its prices lack.
        if symbol in FakeProvider.UNPRICED or re.fullmatch(r"[A-Z]{4}X", symbol):
            raise NotCarried


def profile_from_env(environ: dict[str, str]) -> Profile:
    """For whichever provider prices are read from, or the same refusal when there is none."""
    if provider_from_env(environ).name == "fake":
        return FakeProfile()
    return AlpacaProfile(
        key=environ.get("ALPACA_API_KEY", ""),
        secret=environ.get("ALPACA_API_SECRET", ""),
        data_url=environ.get("ALPACA_DATA_URL", ALPACA_DATA_URL),
        assets_url=environ.get("ALPACA_ASSETS_URL", ALPACA_ASSETS_URL),
    )


def symbol_about(
    profile: Profile, second: CloseSource | None, symbol: str, may_ask_second: bool
) -> SymbolAbout:
    """What the symbol is. A clean no from the first source goes to the second, where funds are."""

    def answer(outcome: str, asked: bool = False, detail: str | None = None) -> SymbolAbout:
        return SymbolAbout(symbol=symbol, outcome=outcome, second_asked=asked, detail=detail)

    try:
        return profile.about(symbol)
    except MarketDataError as exc:
        return answer("could_not_ask", detail=str(exc))
    except NotCarried:
        pass
    if second is None or is_crypto(symbol):
        return answer("not_carried")
    if not may_ask_second:
        return answer("could_not_ask", detail=f"{second.label} has no requests to spare right now")
    try:
        found = second.about(symbol)
    except MarketDataError as exc:
        return answer("could_not_ask", asked=True, detail=str(exc))
    return found.model_copy(update={"second_asked": True}) if found else answer("not_carried", True)


def symbol_actions(
    profile: Profile, second: CloseSource | None, symbol: str, may_ask_second: bool
) -> SymbolActions:
    """Dividends and splits of the last five years.

    The first source gives a fund it never had the same empty answer as a share that paid nothing,
    so only the caller knows when the second is worth a request: when that is who prices it.
    """
    today = datetime.now(NEW_YORK).date()
    since = today - ACTIONS_BACK
    try:
        first = profile.actions(symbol, since)
    except MarketDataError as exc:
        first = _no_actions(symbol, since, "could_not_ask", str(exc))
    except NotInPlan:
        first = _no_actions(symbol, since, "not_in_plan")
    except NotCarried:
        first = _no_actions(symbol, since, "not_carried")
    if first.outcome == "found" or second is None or not may_ask_second:
        return first
    try:
        paid = second.payouts(symbol, since, today)
    except MarketDataError as exc:
        return _no_actions(symbol, since, "could_not_ask", str(exc), asked=True)
    if paid is None:
        return first.model_copy(update={"second_asked": True})
    return _actions(symbol, second.name, since, *paid).model_copy(update={"second_asked": True})


def symbol_dividends(
    profile: Profile, second: CloseSource | None, symbol: str, since: date, ask_second: bool
) -> SymbolActions:
    """What a symbol paid out since a day, from one source and never from two put together.

    The first source's documentation does not say how far back it goes, and says it leaves out what
    it has not processed yet. So a short list can look whole. The caller knows how often the symbol
    pays, and asks for the ``second`` source's list instead when the first one's has a hole in it.
    """
    if ask_second:
        if second is None:
            return _no_actions(
                symbol, since, "could_not_ask", "There is no second price source to ask"
            )
        try:
            paid = second.payouts(symbol, since, datetime.now(NEW_YORK).date())
        except MarketDataError as exc:
            return _no_actions(symbol, since, "could_not_ask", str(exc), asked=True)
        if paid is None:
            return _no_actions(symbol, since, "not_carried", asked=True)
        return _actions(symbol, second.name, since, *paid).model_copy(update={"second_asked": True})
    try:
        return profile.dividends(symbol, since)
    except MarketDataError as exc:
        return _no_actions(symbol, since, "could_not_ask", str(exc))
    except NotInPlan:
        return _no_actions(symbol, since, "not_in_plan")
    except NotCarried:
        return _no_actions(symbol, since, "not_carried")


def _no_actions(
    symbol: str, since: date, outcome: str, detail: str | None = None, asked: bool = False
) -> SymbolActions:
    return SymbolActions(
        symbol=symbol, outcome=outcome, since=since, detail=detail, second_asked=asked
    )


def symbol_news(profile: Profile, symbol: str) -> SymbolNews:
    """The newest headlines of the last thirty days."""
    since = datetime.now(NEW_YORK).date() - NEWS_BACK

    def answer(outcome: str, detail: str | None = None) -> SymbolNews:
        return SymbolNews(symbol=symbol, outcome=outcome, since=since, detail=detail)

    try:
        return profile.news(symbol, since)
    except MarketDataError as exc:
        return answer("could_not_ask", str(exc))
    except NotInPlan:
        return answer("not_in_plan")
    except NotCarried:
        return answer("not_carried")


__all__ = [
    "AlpacaProfile",
    "FakeProfile",
    "profile_from_env",
    "symbol_about",
    "symbol_actions",
    "symbol_dividends",
    "symbol_news",
]
