"""Сервер аккаунтов Point: вход по Google, круг устройств, изоляция (#471).

Три вещи, которые здесь важнее удобства:

1. **Слепота.** Этот срез не возит ни байта содержимого. Он знает, чьи устройства, — и всё.
2. **Изоляция — форма запроса, а не проверка** (см. `store.py`).
3. **Ни один секрет не попадает в раздаваемый артефакт.** Учётные данные Google живут
   только здесь, в окружении службы; устройство в OAuth не участвует вовсе.

Поток входа «как у телевизора»:

    устройство                     сервер                          Google
        │ POST /auth/start ──────────►│
        │ ◄── login_id + пропуск на забор + код «K7-42Q» + адрес страницы
        │ открыть браузер ───────────►│ GET /login?d=<login_id>  (код сверяется глазами)
        │                             │ ── Authorization Code + PKCE ──►│
        │                             │ ◄──────── id_token (sub, email) │
        │ GET /auth/session/<login_id>│
        │ ◄── device_id + device_token (один раз)
"""
from __future__ import annotations

import os

import asyncio
import base64
import contextlib
import threading
import re
import hashlib
import hmac
import sqlite3
import time
import urllib.parse
from dataclasses import dataclass
from typing import Callable, Iterator

from fastapi import Depends, FastAPI, Request
from fastapi.exceptions import HTTPException, RequestValidationError
from fastapi import Response
from fastapi.responses import HTMLResponse, JSONResponse, PlainTextResponse, RedirectResponse, StreamingResponse
from starlette.background import BackgroundTask
from starlette.requests import ClientDisconnect
from starlette.formparsers import MultiPartException, MultiPartParser
from starlette.datastructures import UploadFile as StarletteUploadFile
from starlette.concurrency import run_in_threadpool
from pydantic import BaseModel, Field
from starlette.exceptions import HTTPException as StarletteHTTPException

from . import db, google as google_mod, i18n, ids, mailbox, pages, push as push_mod, store, upload_page
from . import vault as vault_mod
from . import ai as ai_mod
from . import bodylimit as bodylimit_mod
from .i18n import t
from .config import Settings, settings_from_env

DEVICE_KINDS = ("PHONE", "PC")

#: Куда сервер возвращает человека после входа, начатого на том же устройстве (#561).
#:
#: Константа, а не поле запроса: адрес возврата, взятый из тела `/auth/start`, превратил бы вход в
#: перенаправление на любой чужой сайт по нашей ссылке. Схема принадлежит приложению Point и
#: объявлена в его манифесте — открыть по ней чужое приложение нельзя.
APP_RETURN = "point://signed-in"


@dataclass
class Deps:
    settings: Settings
    google: google_mod.GoogleIdentity
    now: Callable[[], int]
    # Кому стучать в телефон (#817). `None` — стучать нечем, и это рабочее состояние.
    knocker: object = None
    # Чем настройки аккаунта зашифрованы на диске.
    vault: vault_mod.SettingsVault | None = None
    # Кто отвечает на пробные AI-действия (#477). Без ключей — никто, и пробы нет.
    ai: ai_mod.AiGateway | None = None


# --- тела запросов ---------------------------------------------------------------------


def one_line(value: str) -> str:
    """Имена и ключи едут строками — перевод строки в значении сломал бы чужой разбор."""
    return (value or "").replace("\r", " ").replace("\n", " ").replace("\t", " ").strip()


class StartRequest(BaseModel):
    kind: str = "PHONE"
    name: str = Field(default="", max_length=64)
    key_agree: str = Field(default="", max_length=512)
    key_sign: str = Field(default="", max_length=512)
    #: Браузер откроется на том же устройстве, откуда начали (#561). Тогда сверять код нечем и
    #: незачем: человек подтверждает вход в приложении, которое сам же секунду назад открыл.
    #: Куда возвращать, устройство НЕ говорит — адрес возврата у сервера свой (см. `APP_RETURN`),
    #: иначе ручка стала бы открытым перенаправлением на что угодно.
    handoff: bool = False


class AiChatRequest(BaseModel):
    """Запрос в формате OpenAI. Модель выбирает сервер: проба идёт только к тем, кто не учится."""

    messages: list[dict] = Field(min_length=1, max_length=20)
    max_tokens: int | None = None


# Запрос пробы до ~6 МБ: снимок в base64 весит на треть больше самого снимка.
AI_MAX_BYTES = 6_000_000

# Остальные запросы — короткие: вход, пропуск, настройки, отметки. Мегабайт — с запасом.
SMALL_MAX_BYTES = 1_000_000

# Файлы человека едут только этими дверями: письмо своему устройству, ссылка «Дать ссылку» и
# страница приёма. Больше, чем человек может занять на диске, не нужно ни одному из них.
_UPLOADS = re.compile(r"^/(mbx/[^/]+|d|u/(?!open$)[^/]+)$")
_RECEIVE_PAGE = re.compile(r"^/u/(?!open$)[^/]+$")


def _close_parser_files(parser) -> None:
    """Временные файлы прерванного разбора — закрыть сразу, а не ждать сборки мусора."""
    for f in list(getattr(parser, "_files_to_close_on_error", [])):
        try:
            f.close()
        except Exception:
            pass


class _ReceiveFormParser(MultiPartParser):
    """Разбор формы страницы приёма — с пределом на заголовки частей.

    Starlette не ограничивает ни число, ни размер заголовков части: один запрос в 52 МБ из
    миллионов крошечных заголовков занимал больше гигабайта памяти — больше, чем есть у
    машины (проверка независимыми рецензентами 27.11.2026). Странице приёма нужны два-три
    заголовка на часть.
    """

    MAX_HEADERS = 16
    MAX_HEADER_BYTES = 8 * 1024

    def on_part_begin(self) -> None:
        super().on_part_begin()
        self._headers_seen = 0
        self._header_bytes = 0

    def _grow(self, n: int) -> None:
        self._header_bytes = getattr(self, "_header_bytes", 0) + n
        if self._header_bytes > self.MAX_HEADER_BYTES:
            raise MultiPartException("Part headers are too large.")

    def on_header_field(self, data: bytes, start: int, end: int) -> None:
        self._grow(end - start)
        super().on_header_field(data, start, end)

    def on_header_value(self, data: bytes, start: int, end: int) -> None:
        self._grow(end - start)
        super().on_header_value(data, start, end)

    def on_header_end(self) -> None:
        self._headers_seen = getattr(self, "_headers_seen", 0) + 1
        if self._headers_seen > self.MAX_HEADERS:
            raise MultiPartException("Too many part headers.")
        super().on_header_end()

# Обёртка формы страницы приёма — границы, заголовки частей, имя файла (в UTF-8 — до сотен
# байт): её объявленный размер не должен отнимать у файла его 50 МБ.
FORM_ENVELOPE_BYTES = 64 * 1024

# Перед отказом тело дочитывается, только если оно не больше этого (см. `_drain`).
DRAIN_MAX_BYTES = 2 * 1024 * 1024

# Свои отправки: до трёх с устройства и до шести у человека всего — устройств у аккаунта
# сколько угодно, и без общего потолка один аккаунт занимал бы диск без счёта.
MAX_IN_FLIGHT_PER_PERSON = 6


def body_limit_for(method: str, path: str) -> int:
    """Предел тела запроса по двери (охота 27.11.2026): объявлен здесь, держит `bodylimit`.

    Двери файлов — один файл (50 МБ) и запас на обёртку формы: больше одного файла за раз сюда
    не приходит, и сверх него сервер не читает ни байта.
    """
    if method == "POST" and _UPLOADS.match(path):
        return mailbox.MAX_BLOB + SMALL_MAX_BYTES
    if path == "/ai/v1/chat/completions":
        return AI_MAX_BYTES
    return SMALL_MAX_BYTES


def body_too_big(path: str) -> HTTPException:
    # Проба отвечает голосом OpenAI — и отказ по размеру тоже: телефон читает его как отказ сервиса.
    if path.startswith("/ai/"):
        return HTTPException(
            status_code=413,
            detail={"error": {"type": "too_big", "message": t("Объект слишком большой для пробного AI-действия.")}},
        )
    if _UPLOADS.match(path):
        return fail(413, "too_big", t(str(mailbox.too_big())))
    return fail(413, "too_big", t("Запрос слишком большой."))


def body_stalled(path: str) -> HTTPException:
    """Тело замерло посреди передачи — обрываем, а не держим место и соединение без конца."""
    return fail(408, "stalled", t("Отправка остановилась — проверьте связь и попробуйте ещё раз."))


class AccountSettingsRequest(BaseModel):
    """Настройки аккаунта строками «ключ=значение»; сервер достаёт из них только `at`."""

    settings: str = Field(default="", max_length=64_000)


class EnrollRequest(BaseModel):
    name: str | None = Field(default=None, max_length=64)
    key_agree: str | None = Field(default=None, max_length=512)
    key_sign: str | None = Field(default=None, max_length=512)


def fail(status: int, code: str, message: str, headers: dict | None = None):
    return HTTPException(status_code=status, detail={"error": code, "message": message}, headers=headers)


# --- приложение ------------------------------------------------------------------------



def _upload_form(box_id: str) -> str:
    """Страница для чужого человека: одно действие и ни одного слова о Point.

    Разметка, стиль и скрипт живут в `upload_page` — там же объяснено, почему портал
    здесь работает индикатором отправки.
    """
    return upload_page.upload_body()


def _require_form_parsing() -> None:
    """Упасть при старте, а не по одной загрузке за раз.

    Живой отказ 2026-08-10: `python-multipart` был объявлен в requirements, но не установлен на
    сервере — и приём файла отвечал 500 на КАЖДУЮ попытку, пока сервер выглядел здоровым:
    `/health` отдавал 200, журнал молчал по существу, а человек видел, что файл «не уходит».
    Половина рабочего сервера хуже честно упавшего: упавший чинят сразу.
    """
    try:
        # Пакет переехал с `multipart` на `python_multipart`; Starlette умеет оба,
        # поэтому и проверка спрашивает оба, а не цементирует одно имя.
        try:
            import python_multipart  # noqa: F401
        except ModuleNotFoundError:
            import multipart  # noqa: F401
    except ModuleNotFoundError as e:  # pragma: no cover - проверяется тестом через подмену
        raise RuntimeError(
            "Не установлен python-multipart — без него приём файла отвечает 500 на каждую "
            "загрузку. Выполните: pip install -r requirements.txt"
        ) from e


MAX_READABLE_TEXT = 200_000

# Сколько ящик держит вопрос без письма (#1400): с запасом короче предела ожидания у прокси перед
# службой и у клиента.
MAX_MAILBOX_WAIT = 25

GEO_SHAPED = re.compile(r"^-?\d{1,2}\.\d+\s*,\s*-?\d{1,3}\.\d+$")


def _vcard_fields(text: str) -> tuple[str, list[tuple[str, str]]]:
    """Имя, телефоны и почты присланной карточки — ровно то, что человек хочет увидеть сразу."""
    name, fields = "", []
    for line in text.splitlines():
        head, _, value = line.partition(":")
        key = head.split(";")[0].strip().upper()
        value = value.strip()
        if not value:
            continue
        if key == "FN" and not name:
            name = value
        elif key == "TEL":
            fields.append((t("Телефон"), value))
        elif key == "EMAIL":
            fields.append((t("Почта"), value))
        elif key == "ORG":
            fields.append((t("Организация"), value))
        elif key == "ADR":
            fields.append((t("Адрес"), value.replace(";", " ").strip()))
    return name, fields


def _geo_point(text: str) -> str | None:
    """`geo:50.45,30.52` или просто пара координат — место, а не файл."""
    body = text.strip()
    if body.lower().startswith("geo:"):
        body = body[4:].split("?")[0].strip()
    return body if GEO_SHAPED.match(body) else None


def _weight(size: int) -> str:
    """Вес человеческими словами: «4,2 МБ» вместо 4404019."""
    if size < 1024:
        return t("%d Б") % size
    if size < 1024 * 1024:
        return t("%d КБ") % round(size / 1024)
    text = t("%.1f МБ") % (size / (1024 * 1024))
    # Десятичная запятая — у украинского и русского; английский пишет точку.
    return text if i18n.current() == "en" else text.replace(".", ",")


def _kind_word(mime: str, name: str) -> str:
    """Чем названо присланное на странице отдачи: PDF, архив, документ, файл."""
    base = (mime or "").split(";")[0].strip().lower()
    tail = name.rsplit(".", 1)[-1].lower() if "." in name else ""
    if base == "application/pdf" or tail == "pdf":
        return "PDF"
    if base in ("application/zip", "application/x-7z-compressed", "application/vnd.rar") or tail in ("zip", "rar", "7z"):
        return t("Архив")
    if tail in ("doc", "docx", "xls", "xlsx", "ppt", "pptx"):
        return t("Документ")
    if base.startswith("video/"):
        return t("Видео")
    return t("Файл")


def browser_media(name: str, mime: str, head: bytes) -> str | None:
    """Only known browser containers, corroborated by their header. Never serve arbitrary HTML as media."""
    ext = name.rsplit(".", 1)[-1].lower() if "." in name else ""
    if len(head) >= 12 and head[4:8] == b"ftyp":
        brand = head[8:12]
        if ext in ("m4a", "m4b") or brand in (b"M4A ", b"M4B ") or mime == "audio/mp4":
            return "audio/mp4"
        if ext == "mov" or brand == b"qt  ":
            return "video/quicktime"
        return "video/mp4"
    if head.startswith(b"OggS"):
        if ext in ("ogv",) or mime == "video/ogg":
            return "video/ogg"
        return "audio/ogg"
    if head.startswith(b"\x1a\x45\xdf\xa3") and (ext == "webm" or mime in ("video/webm", "audio/webm")):
        return "audio/webm" if mime == "audio/webm" else "video/webm"
    if head.startswith(b"RIFF") and head[8:12] == b"WAVE":
        return "audio/wav"
    if head.startswith(b"fLaC"):
        return "audio/flac"
    if head.startswith(b"ID3") or (len(head) >= 2 and head[0] == 255 and head[1] & 0xe0 == 0xe0 and ext == "mp3"):
        return "audio/mpeg"
    return None


def _readable_text(mime: str, data: bytes) -> bool:
    """
    Присланное можно прочитать глазами прямо на странице.

    Судим по содержимому, а не только по заявленному типу: имя файла и mime приходят от
    отправителя, а решать, что показать человеку, приходится по тому, что действительно
    лежит в байтах. Большой текст остаётся файлом — страница на мегабайт не помощь.
    """
    if len(data) > MAX_READABLE_TEXT:
        return False
    base = (mime or "").split(";")[0].strip().lower()
    if base and not (base.startswith("text/") or base in ("application/json", "application/xml")):
        return False
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError:
        return False
    return bool(text.strip()) and "\x00" not in text


# Чьи сборки Point вправе открывать ссылки `/d/…` (`/.well-known/assetlinks.json`, #1083).
# Отпечатки SHA-256 сертификатов подписи — публичные, не секрет.

# Ключ релиза с 2026-11-26: прежний потерян при переезде на новый компьютер. Им подписаны
# сборки с сайта; в Google Play он только ключ загрузки.
RELEASE_KEY = "5A:51:00:AD:C6:34:2C:D3:4F:90:57:61:A7:A6:CC:47:63:9A:5C:64:53:DE:92:23:B7:75:42:42:4E:1A:6B:09"
# Потерянный ключ релиза: им подписаны v0.3.7 и прежние сборки с сайта.
LOST_RELEASE_KEY = "A9:55:88:14:C0:C1:BC:30:FB:BD:CE:7C:5E:7C:55:50:A7:AB:3D:1D:C4:BE:9A:7F:53:A0:D0:DC:6A:5C:E3:19"
# Ключ подписи Google Play (решение владельца 2026-11-26: «Ключ Google»): им Play подписывает
# Point, который ставят из магазина. Отпечаток — из Play Console, «Подписи приложений».
PLAY_SIGNING_KEY = "11:1A:34:78:A8:7C:92:A0:8C:95:E6:3A:5F:56:3F:E8:5B:C8:1D:9C:D2:DC:11:44:F8:A5:BD:12:94:BA:8F:1F"
# Debug-ключ стенда.
DEBUG_STAND_KEY = "F3:D9:DF:F6:D8:96:66:BE:F8:79:37:A4:A9:AF:3F:AF:B2:C7:F6:1C:D3:0D:BE:87:8A:FA:7C:27:90:08:20:F3"

APP_LINK_TARGETS = {
    # Пакет Point с 2026-11-26: в Google Play `com.point` занят чужим приложением.
    "app.leerio.point": (PLAY_SIGNING_KEY, RELEASE_KEY, DEBUG_STAND_KEY),
    # Прежний пакет: так подписаны и так называются сборки, которые уже стоят у людей. Остаётся,
    # пока они есть, — иначе у них ссылка уйдёт в браузер, хотя Point установлен.
    "com.point": (RELEASE_KEY, LOST_RELEASE_KEY, DEBUG_STAND_KEY),
}

# Отпечаток выложенного кода (#1231): его кладёт рядом с кодом `tools/deploy-server.sh`.
DEPLOYED_FILE = "deployed.txt"
DEPLOYED_UNKNOWN = "неизвестен"

# Ищется он именно рядом с кодом, а не в `POINT_SERVER_ROOT`: каталог данных службы и каталог,
# куда легли `.py`, — не обязательно одно и то же, а отпечаток обязан лежать ровно у того кода,
# который сейчас работает.
CODE_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def _deployed_code(code_dir: str) -> str:
    """
    Какой код работает на этой машине.

    Между «слито в main» и «работает у человека» не было ни одного сигнала: код правился в
    репозитории, а на боевой машине жила копия постарше — так страница приёма файла неделю
    отвечала 500 (#723), а человеческие ответы на ошибки прожили недели английскими (#1130).
    Оба раза расхождение нашёл человек, а не прогон. Теперь сервер называет себя сам, и
    сверить его с main может кто угодно, у кого есть публичный адрес.

    Файла нет — значит выкладывали не скриптом, и назвать код нечем. Это тоже ответ: он
    честнее молчания и роняет сверку так же, как расхождение.
    """
    try:
        with open(os.path.join(code_dir, DEPLOYED_FILE), encoding="utf-8") as stamp:
            first = stamp.readline().strip()
    except OSError:
        return DEPLOYED_UNKNOWN
    return first[:120] if first else DEPLOYED_UNKNOWN


def create_app(
    settings: Settings | None = None,
    google: google_mod.GoogleIdentity | None = None,
    now: Callable[[], int] | None = None,
    knocker: object | None = None,
    ai: ai_mod.AiGateway | None = None,
) -> FastAPI:
    _require_form_parsing()
    settings = settings or settings_from_env()
    if google is None:
        google = (
            google_mod.HttpGoogleIdentity(
                settings.google_client_id, settings.google_client_secret, settings.redirect_uri
            )
            if settings.google_configured
            else google_mod.UnconfiguredGoogle()
        )
    db.init(settings.db_path)

    app = FastAPI(title="Point server", docs_url=None, redoc_url=None, openapi_url=None)
    # Предел тела — по пришедшим байтам и до разбора, раньше проверки пропуска (охота 27.11.2026).
    app.add_middleware(
        bodylimit_mod.BodyLimit, limit_for=body_limit_for, refusal=body_too_big, stalled=body_stalled,
        # Два часа на тело: 50 МБ — это 7 КБ/с, живая отправка со слабой связью успевает, а
        # отправка по байту не держит место без конца (проверка рецензентами 27.11.2026).
        max_seconds=7200,
    )
    if knocker is None:
        # Ключа нет — Point работает без стука: просьба разбирается при открытии.
        knocker = push_mod.knocker(settings.fcm_key_path)
    app.state.deps = Deps(
        settings=settings,
        google=google,
        now=now or (lambda: int(time.time())),
        knocker=knocker,
        vault=vault_mod.SettingsVault(vault_mod.load_or_create_key(settings.settings_key_file)),
        ai=ai if ai is not None else ai_mod.HttpAiGateway(ai_mod.upstreams(
            settings.ai_groq_key, settings.ai_cloudflare_key, settings.ai_cloudflare_account,
        )),
    )

    def deps(request: Request) -> Deps:
        return request.app.state.deps

    def conn_of(request: Request) -> Iterator[sqlite3.Connection]:
        conn = db.connect(request.app.state.deps.settings.db_path)
        try:
            yield conn
        finally:
            conn.close()

    def bearer(request: Request) -> str:
        raw = request.headers.get("Authorization", "")
        return raw[7:].strip() if raw[:7].lower() == "bearer " else ""

    def caller(
        request: Request,
        conn: sqlite3.Connection = Depends(conn_of),
        d: Deps = Depends(deps),
    ) -> store.Caller:
        who = store.device_by_token(conn, bearer(request), d.now())
        if not who:
            # Отозванное устройство попадает сюда же — и это ровно то, чего мы хотели:
            # «Отключить» действует на следующем же запросе, без списка отозванных.
            raise fail(
                401,
                "no_pass",
                t("Устройство не в аккаунте. Войдите заново."),
                headers={"WWW-Authenticate": "Bearer"},
            )
        return who

    @app.exception_handler(StarletteHTTPException)
    async def _http_error(request: Request, exc: StarletteHTTPException):
        # Страница приёма без скрипта получает отказ страницей: человеку — слова, а не JSON.
        if (request.method == "POST" and _RECEIVE_PAGE.match(request.url.path)
                and isinstance(exc.detail, dict) and exc.status_code in (400, 408, 413)):
            said = str(exc.detail.get("message", ""))
            page_ = pages.too_big_page(said) if exc.status_code == 413 else pages.upload_failed_page(said)
            return HTMLResponse(page_, status_code=exc.status_code)
        body = exc.detail if isinstance(exc.detail, dict) else {
            "error": "http_%d" % exc.status_code,
            "message": str(exc.detail),
        }
        return JSONResponse(body, status_code=exc.status_code, headers=exc.headers)

    @app.exception_handler(RequestValidationError)
    async def _validation_error(request: Request, exc: RequestValidationError):
        """Отказ проверки тела — тем же голосом, что и свои отказы (#1130).

        Стандартный ответ FastAPI — технический английский с `loc`/`ctx` и ЭХОМ присланного
        (`input`): сервер, который не возит ни байта содержимого, возвращал бы присланное
        обратно в теле ошибки. Поэтому здесь короткая русская фраза и ничего из запроса.
        Битый JSON приходит этим же исключением (тип `json_invalid`) — различаем только
        формулировку, не раскрывая ввод.
        """
        unreadable = any(e.get("type") == "json_invalid" for e in exc.errors())
        if unreadable:
            body = {"error": "bad_json", "message": t("Запрос не читается — проверьте данные и попробуйте ещё раз.")}
        else:
            body = {"error": "bad_request", "message": t("Запрос не подходит по форме — проверьте данные и попробуйте ещё раз.")}
        return JSONResponse(body, status_code=422)

    @app.middleware("http")
    async def _hygiene(request: Request, call_next):
        # Язык человека — на весь запрос (#1473): страницы и отказы читают его через `t`.
        token = i18n.use(i18n.lang_from(request.headers.get("accept-language")))
        try:
            response = await call_next(request)
        finally:
            i18n.reset(token)
        response.headers.setdefault("Vary", "Accept-Language")
        # `no-referrer` — не украшение: без него адрес страницы входа (в нём `login_id`)
        # уехал бы в Google заголовком Referer.
        response.headers.setdefault("Referrer-Policy", "no-referrer")
        response.headers.setdefault("X-Content-Type-Options", "nosniff")
        response.headers.setdefault("Cache-Control", "no-store")
        return response

    # --- здоровье ----------------------------------------------------------------------

    @app.get("/health")
    def health() -> PlainTextResponse:
        # Второе слово — выложенный код (#1231). Читается на каждом запросе: ответ про то, какой
        # код работает, не должен зависеть от того, когда службу поднимали в последний раз.
        return PlainTextResponse("ok " + _deployed_code(CODE_DIR))

    # Ссылка Point у получателя с Point открывается в Point (#1083): Android проверяет
    # этот файл, прежде чем отдать https-ссылку приложению. Без файла система показывала бы
    # диалог выбора, что хуже обоих.
    @app.get("/.well-known/assetlinks.json")
    def assetlinks() -> JSONResponse:
        return JSONResponse(
            [
                {
                    "relation": ["delegate_permission/common.handle_all_urls"],
                    "target": {
                        "namespace": "android_app",
                        "package_name": package,
                        "sha256_cert_fingerprints": list(prints),
                    },
                }
                for package, prints in APP_LINK_TARGETS.items()
            ],
        )

    # --- обещания о данных -------------------------------------------------------------
    #
    # Обе страницы открыты и не требуют ни пропуска, ни установленного приложения: магазин
    # требует, чтобы человек мог прочитать их до того, как что-то поставит, и чтобы уйти можно
    # было даже без доступа к телефону.

    @app.get("/privacy", response_class=HTMLResponse)
    def privacy() -> HTMLResponse:
        return HTMLResponse(pages.privacy_page())

    @app.get("/delete-account", response_class=HTMLResponse)
    def deletion() -> HTMLResponse:
        return HTMLResponse(pages.deletion_page())

    # --- вход --------------------------------------------------------------------------

    @app.post("/auth/start")
    def auth_start(
        body: StartRequest,
        conn: sqlite3.Connection = Depends(conn_of),
        d: Deps = Depends(deps),
    ):
        kind = one_line(body.kind).upper()
        if kind not in DEVICE_KINDS:
            raise fail(400, "bad_kind", t("Устройство бывает PHONE или PC."))
        now = d.now()
        store.sweep_logins(conn, now)  # просроченные входы уходят сами, отдельного сторожа нет
        login_id, claim_token, code = ids.opaque(32), ids.opaque(32), ids.user_code()
        store.create_login(
            conn,
            login_id=login_id,
            claim_token=claim_token,
            code=code,
            kind=kind,
            name=one_line(body.name),
            key_agree=one_line(body.key_agree),
            key_sign=one_line(body.key_sign),
            now=now,
            ttl=d.settings.login_ttl,
            handoff=bool(body.handoff),
        )
        return {
            "login_id": login_id,
            # Пропуск на забор: `login_id` знает и браузер (он в адресе страницы), поэтому
            # забирать пропуск аккаунта по одному лишь `login_id` было бы дырой.
            "claim_token": claim_token,
            "user_code": code,
            "login_url": d.settings.login_url(login_id),
            "expires_in": d.settings.login_ttl,
            "interval": d.settings.poll_interval,
            # Каким будет вход, решает сервер и говорит вслух: устройству не нужно помнить, что
            # оно просило, а экрану — гадать, показывать код или нет.
            "handoff": bool(body.handoff),
        }

    def to_google(conn: sqlite3.Connection, login_id: str, dep: Deps):
        """Отправить человека к Google: PKCE, `state`, перенаправление.

        Одна функция на две двери — страницу со сверкой кода и вход одним шагом (#561), — потому
        что расходиться им не в чем: разница только в том, спрашивают ли человека лишний раз.
        """
        verifier = ids.opaque(32)
        challenge = (
            base64.urlsafe_b64encode(hashlib.sha256(verifier.encode("ascii")).digest())
            .decode("ascii")
            .rstrip("=")
        )
        # `state` заводится только сейчас и НЕ равен `login_id`: адресу, по которому
        # устройство забирает пропуск, нечего делать в адресной строке Google.
        state = ids.opaque(32)
        store.start_oauth(conn, login_id, state, verifier)
        try:
            url = dep.google.authorize_url(state=state, challenge=challenge)
        except google_mod.GoogleError as e:
            return HTMLResponse(pages.failed_page(i18n.t_reason(str(e))), status_code=503)
        return RedirectResponse(url, status_code=303)

    @app.get("/login", response_class=HTMLResponse)
    def login_page(d: str = "", conn: sqlite3.Connection = Depends(conn_of), dep: Deps = Depends(deps)):
        row = store.login(conn, d, dep.now())
        if not row or row["claimed_at"]:
            return HTMLResponse(pages.gone_page(), status_code=404)
        # Вход начат на этом же устройстве — страница со сверкой кода была бы лишним экраном между
        # «Войти» и выбором аккаунта. Человек нажал «Войти» секунду назад; спрашивать его «вы точно
        # хотели войти?» — это не защита, а шаг.
        if row["handoff"] and not row["done_at"]:
            return to_google(conn, row["id"], dep)
        return HTMLResponse(pages.login_page(row["id"], row["user_code"]))

    @app.post("/login")
    async def login_go(
        request: Request,
        conn: sqlite3.Connection = Depends(conn_of),
        dep: Deps = Depends(deps),
    ):
        # Тело формы разбираем сами: одна строка `urllib` против ещё одной зависимости.
        raw = (await request.body()).decode("utf-8", "replace")
        login_id = urllib.parse.parse_qs(raw).get("d", [""])[0]
        row = store.login(conn, login_id, dep.now())
        if not row or row["claimed_at"] or row["done_at"]:
            return HTMLResponse(pages.gone_page(), status_code=404)
        return to_google(conn, login_id, dep)

    @app.get("/auth/callback", response_class=HTMLResponse)
    def auth_callback(
        code: str = "",
        state: str = "",
        error: str = "",
        conn: sqlite3.Connection = Depends(conn_of),
        d: Deps = Depends(deps),
    ):
        now = d.now()
        row = store.login_by_state(conn, state, now)
        if not row or row["done_at"] or row["claimed_at"]:
            return HTMLResponse(pages.gone_page(), status_code=404)
        if error or not code:
            return HTMLResponse(pages.failed_page(t("Google не подтвердил вход.")), status_code=400)
        try:
            person = d.google.exchange(code=code, verifier=row["verifier"])
        except google_mod.GoogleError as e:
            return HTMLResponse(pages.failed_page(i18n.t_reason(str(e))), status_code=502)
        user_id = store.upsert_user(
            conn,
            google_sub=person.sub,
            email=one_line(person.email),
            name=one_line(person.name),
            now=now,
        )
        store.finish_login(conn, row["id"], user_id, now)
        # Вход начат в том же устройстве — возвращаем человека в Point сами, а не просим закрыть
        # вкладку и вернуться (#561). Адрес возврата — наша собственная константа, ничего из
        # запроса в него не попадает: принимать его от клиента значило бы завести перенаправление
        # на любой чужой адрес по нашей ссылке.
        if row["handoff"]:
            return HTMLResponse(pages.return_page(APP_RETURN))
        return HTMLResponse(pages.done_page(row["user_code"]))

    @app.get("/auth/session/{login_id}")
    def auth_session(
        login_id: str,
        request: Request,
        conn: sqlite3.Connection = Depends(conn_of),
        d: Deps = Depends(deps),
    ):
        now = d.now()
        row = store.login(conn, login_id, now)
        # Просроченный, чужой и уже забранный вход отвечают одинаково: «такого нет».
        # Разные ответы рассказали бы перебирающему, какой из адресов существует.
        if (
            not row
            or row["claimed_at"]
            or not hmac.compare_digest(row["claim_sha256"], ids.sha256_hex(bearer(request)))
        ):
            raise fail(404, "no_login", t("Вход не найден или уже завершён. Начните заново."))
        if not row["done_at"] or not row["user_id"]:
            return JSONResponse(
                {"status": "pending", "user_code": row["user_code"], "interval": d.settings.poll_interval},
                status_code=202,
            )
        if not store.claim_login(conn, login_id, now):
            raise fail(404, "no_login", t("Вход уже забран."))
        device_id = store.add_device(
            conn,
            user_id=row["user_id"],
            kind=row["kind"],
            name=row["name"],
            key_agree=row["key_agree"],
            key_sign=row["key_sign"],
            now=now,
        )
        token = store.issue_token(conn, device_id, now)
        person = store.user(conn, row["user_id"])
        return {
            "status": "ready",
            "device_id": device_id,
            "device_token": token,
            "kind": row["kind"],
            "name": row["name"],
            "account": {"email": person["email"], "name": person["name"]},
        }

    # --- круг устройств ----------------------------------------------------------------

    def device_json(row: sqlite3.Row, me: store.Caller, now: int, window: int) -> dict:
        return {
            "id": row["id"],
            "kind": row["kind"],
            "name": row["name"],
            "key_agree": row["key_agree"],
            "key_sign": row["key_sign"],
            "code": ids.device_code(row["key_agree"], row["key_sign"]),
            "created_at": row["created_at"],
            "last_seen": row["last_seen"],
            "online": (now - row["last_seen"]) <= window,
            "self": row["id"] == me.device_id,
        }

    @app.post("/enroll")
    def enroll(
        body: EnrollRequest,
        conn: sqlite3.Connection = Depends(conn_of),
        me: store.Caller = Depends(caller),
        d: Deps = Depends(deps),
    ):
        """Устройство объявляет кругу своё имя и свои ОТКРЫТЫЕ ключи.

        В круг оно попало входом — отдельного «пейринга» больше нет. Здесь оно лишь
        рассказывает остальным, чем с ним говорить. Закрытые половины ключей сервер не
        видит никогда: они не покидают устройство (проект, раздел 4).
        """
        store.update_device(
            conn,
            user_id=me.user_id,
            device_id=me.device_id,
            name=None if body.name is None else one_line(body.name),
            key_agree=None if body.key_agree is None else one_line(body.key_agree),
            key_sign=None if body.key_sign is None else one_line(body.key_sign),
        )
        row = store.device(conn, me.user_id, me.device_id)
        if not row:  # pragma: no cover - устройство отозвали между двумя запросами
            raise fail(401, "no_pass", t("Устройство отключено."))
        return device_json(row, me, d.now(), d.settings.online_window)

    @app.get("/circle")
    def circle(
        conn: sqlite3.Connection = Depends(conn_of),
        me: store.Caller = Depends(caller),
        d: Deps = Depends(deps),
    ):
        now = d.now()
        rows = store.circle(conn, me.user_id)
        return {
            "account": {"email": me.email, "name": me.name},
            "devices": [device_json(r, me, now, d.settings.online_window) for r in rows],
        }

    @app.get("/me")
    def me_(
        conn: sqlite3.Connection = Depends(conn_of),
        me: store.Caller = Depends(caller),
        d: Deps = Depends(deps),
    ):
        row = store.device(conn, me.user_id, me.device_id)
        return {
            "account": {"email": me.email, "name": me.name},
            "device": device_json(row, me, d.now(), d.settings.online_window),
        }

    # --- настройки аккаунта ----------------------------------------------------------
    # Едут за человеком, а не за кругом: любое устройство, вошедшее в аккаунт, получает
    # их сразу, без участия других устройств (владелец 26.11.2026 — «оно должно зависеть
    # только от аккаунта, не от круга»).

    @app.get("/account/settings")
    def get_account_settings(
        conn: sqlite3.Connection = Depends(conn_of),
        me: store.Caller = Depends(caller),
        d: Deps = Depends(deps),
    ):
        row = store.account_settings(conn, me.user_id)
        text = d.vault.open(me.user_id, row["data"]) if row else None
        if text is None:
            # Нет строки или её нечем открыть (ключ сервера пропал) — для устройства это
            # «настроек ещё нет»: оно положит свои, и всё поедет дальше.
            return {"settings": "", "at": 0}
        return {"settings": text, "at": row["at"]}

    @app.put("/account/settings")
    def put_account_settings(
        body: AccountSettingsRequest,
        conn: sqlite3.Connection = Depends(conn_of),
        me: store.Caller = Depends(caller),
        d: Deps = Depends(deps),
    ):
        text = (body.settings or "").strip()
        if not text:
            raise fail(400, "no_settings", t("Настройки приехали пустыми."))
        at = 0
        for line in text.splitlines():
            if line.startswith("at="):
                at = int(line[3:]) if line[3:].isdigit() else 0
                break
        data = d.vault.seal(me.user_id, text)
        if not store.put_account_settings(conn, user_id=me.user_id, data=data, at=at, now=d.now()):
            raise fail(409, "stale_settings", t("На сервере лежат более новые настройки."))
        return {"ok": True, "at": at}

    # --- AI без своего ключа (#477) --------------------------------------------------
    # Пробные действия через сервер Point. Отказы — голосом OpenAI: телефон читает их как
    # отказ любого такого сервиса, своего клиента под эту дверь у него нет.

    def ai_refusal(status: int, code: str, message: str) -> JSONResponse:
        return JSONResponse({"error": {"type": code, "message": message}}, status_code=status)

    @app.get("/ai/offer")
    def ai_offer(conn: sqlite3.Connection = Depends(conn_of), d: Deps = Depends(deps)):
        """Есть ли проба и на сколько действий — без входа: по нему телефон честно зовёт войти."""
        return {"available": d.ai.available, "trial": d.settings.ai_trial, "day_available": ai_day_available(conn, d)}

    def ai_day_available(conn: sqlite3.Connection, d: Deps) -> bool:
        day = time.strftime("%Y-%m-%d", time.gmtime(d.now()))
        return store.ai_day_used(conn, day) < d.settings.ai_daily_cap

    @app.get("/ai/quota")
    def ai_quota(
        conn: sqlite3.Connection = Depends(conn_of),
        me: store.Caller = Depends(caller),
        d: Deps = Depends(deps),
    ):
        left = max(0, d.settings.ai_trial - store.ai_used(conn, me.user_id))
        return {"available": d.ai.available, "left": left, "trial": d.settings.ai_trial, "day_available": ai_day_available(conn, d)}

    @app.post("/ai/v1/chat/completions")
    def ai_chat(
        body: AiChatRequest,
        conn: sqlite3.Connection = Depends(conn_of),
        me: store.Caller = Depends(caller),
        d: Deps = Depends(deps),
    ):
        # Размер держит прослойка `bodylimit` — по пришедшим байтам, а не по заголовку.
        if not d.ai.available:
            return ai_refusal(503, "ai_off", t("Пробные AI-действия сейчас недоступны."))
        # Действие занимается до вызова сервиса, а не списывается после: иначе одновременные
        # запросы все проходили проверку остатка (охота 27.11.2026).
        day = time.strftime("%Y-%m-%d", time.gmtime(d.now()))
        verdict = store.ai_reserve(
            conn, user_id=me.user_id, day=day,
            trial=d.settings.ai_trial, daily_cap=d.settings.ai_daily_cap, now=d.now(),
        )
        if verdict == "trial_over":
            return ai_refusal(402, "trial_over", t("Пробные AI-действия кончились — задайте свой ключ."))
        if verdict == "day_over":
            return ai_refusal(429, "day_over", t("Пробные AI-действия на сегодня разобраны. Попробуйте завтра."))
        try:
            status, payload, _ = d.ai.ask(body.messages, min(body.max_tokens or ai_mod.MAX_TOKENS, ai_mod.MAX_TOKENS))
        except Exception:
            # Занятое действие возвращается при любом срыве, не только при названном отказе.
            status, payload = 500, b""
        if status != 200 or not ai_mod.answered(payload):
            store.ai_refund(conn, user_id=me.user_id, day=day)
            return ai_refusal(502, "ai_failed", t("Сервисы AI сейчас не отвечают. Попробуйте позже."))
        left = max(0, d.settings.ai_trial - store.ai_used(conn, me.user_id))
        return Response(payload, media_type="application/json", headers={"X-Point-Ai-Left": str(left)})

    @app.post("/devices/{device_id}/revoke")
    def revoke(
        device_id: str,
        conn: sqlite3.Connection = Depends(conn_of),
        me: store.Caller = Depends(caller),
        d: Deps = Depends(deps),
    ):
        """«Потерял телефон» — и он теряет доступ на следующем же своём запросе.

        Отключить себя — это «Выйти»: отдельной ручки для выхода не заводим.
        """
        if not store.revoke_device(conn, user_id=me.user_id, device_id=device_id, now=d.now()):
            raise fail(404, "no_device", t("Такого устройства в вашем круге нет."))
        # Пропуск отозван — но письма, лежащие в ящике этого устройства, остались бы на диске
        # навсегда. «Выйти» означает «меня здесь больше нет», а не «я больше не захожу».
        with mailbox.user_lock(me.user_id):
            mailbox.forget_device(os.path.join(d.settings.root, "blobs"), me.user_id, device_id)
        return {"revoked": device_id, "self": device_id == me.device_id}

    @app.put("/devices/{device_id}/push")
    async def push_address(
        device_id: str,
        request: Request,
        conn: sqlite3.Connection = Depends(conn_of),
        me: store.Caller = Depends(caller),
    ):
        """Устройство говорит, куда в него стучать (#817).

        Только про себя: чужой адрес здесь означал бы возможность дёргать чужой телефон.
        """
        if device_id != me.device_id:
            raise fail(403, "not_yours", t("Адрес для стука устройство сообщает только про себя."))
        address = one_line((await request.body()).decode("utf-8", "replace"))
        store.set_push_address(conn, user_id=me.user_id, device_id=device_id, address=address)
        return {"heard": bool(address)}

    @app.post("/devices/{device_id}/knock")
    def knock(
        device_id: str,
        conn: sqlite3.Connection = Depends(conn_of),
        me: store.Caller = Depends(caller),
        d: Deps = Depends(deps),
    ):
        """Постучать в устройство своего круга: «зайди, для тебя что-то есть».

        Через Google уходит одно слово. Что именно ждёт человека, знает только его
        собственное устройство — оно и сходит за просьбой.

        Молчание — не ошибка: без ключа Firebase, без адреса и с мёртвым адресом Point
        продолжает работать, просто человек узнает о просьбе, когда откроет Point сам.

        `knocked` — про почту, а не про телефон (#1108). Сервер знает ровно одно: взяла ли
        почта письмо. Проснулся ли от него закрытый Point, отсюда не видно — Google
        принимает письмо и для выключенного телефона, а остановленное человеком
        приложение Android не будит вовсе. Поэтому «разбудили» здесь не обещается:
        проснулся телефон или нет, видит компьютер — по тому, пришли к нему за просьбой
        или так и не пришли.
        """
        if not store.device(conn, me.user_id, device_id):
            raise fail(404, "no_device", t("Такого устройства в вашем круге нет."))
        address = store.push_address(conn, me.user_id, device_id)
        if d.knocker is None or not address:
            return {"knocked": False, "why": "no_key" if d.knocker is None else "no_address"}
        try:
            heard = d.knocker.knock(address)
        except push_mod.Silent:
            return {"knocked": False, "why": "silent"}
        if not heard:
            # Адрес умер вместе с переустановкой приложения — держать его незачем.
            store.set_push_address(conn, user_id=me.user_id, device_id=device_id, address="")
        return {"knocked": heard}

    @app.delete("/account")
    def delete_account(
        conn: sqlite3.Connection = Depends(conn_of),
        me: store.Caller = Depends(caller),
        d: Deps = Depends(deps),
    ):
        """«Удалить всё моё» — учётная запись, все устройства и все байты немедленно.

        Записи без байтов — это не удаление, а обещание удаления: файл, выложенный по ссылке,
        продолжал бы раздаваться и после того, как человек ушёл.
        """
        # Под замком человека: запись присланного не проскочит между удалением записи и байтов.
        with mailbox.user_lock(me.user_id):
            store.delete_account(conn, me.user_id)
            mailbox.forget_user(os.path.join(d.settings.root, "blobs"), me.user_id)
        return {"deleted": True}

    # --- Ящики, ссылки и приём файлов под аккаунтом (#476) --------------------------------
    #
    # Переезд с релея. Пропуск — токен устройства, а не знание адреса; `user_id` берётся из
    # пропуска и входит в каждое обращение к диску. Три ручки ниже намеренно открыты для чужого
    # браузера: у человека, которому дали ссылку, пропуска нет и быть не может.

    def _blobs_root(d: Deps) -> str:
        return os.path.join(d.settings.root, "blobs")

    def _busy(e: Exception) -> HTTPException:
        """Временный отказ — 503 с подсказкой, когда повторить, а не 507: 507 клиенты читают
        как «слишком большой файл», и человек слышал неправду (проверка рецензентами)."""
        return fail(503, "busy", t(str(e)), headers={"Retry-After": "30"})

    # Сколько отправок идёт прямо сейчас — в памяти процесса, а не по файлам на диске. Сервер —
    # один процесс: счёт точен, после перезапуска начинается с нуля, и убирать при старте
    # ничего не нужно. Прежняя уборка при старте рвала отправки, которые старый процесс ещё
    # дописывал во время выкладки (проверка рецензентами 27.11.2026).
    uploads_lock = threading.Lock()
    uploads_now: dict[tuple[str, str], int] = {}
    app.state.uploads = uploads_now

    @contextlib.contextmanager
    def _one_more_upload(key: tuple[str, str], limit: int = mailbox.MAX_IN_FLIGHT):
        with uploads_lock:
            if uploads_now.get(key, 0) >= limit:
                raise mailbox.Busy("Прежние отправки ещё идут — дождитесь их и попробуйте снова")
            uploads_now[key] = uploads_now.get(key, 0) + 1
        try:
            yield
        finally:
            with uploads_lock:
                uploads_now[key] -= 1
                if uploads_now[key] <= 0:
                    del uploads_now[key]

    async def _drain(request: Request) -> None:
        """Отказ до чтения тела доходит до клиента надёжнее, если тело дочитано и выброшено:
        клиент сначала пишет всё и только потом читает ответ. Но только небольшое тело: гнать
        50 МБ по мобильной связи ради слова «не сейчас» — дороже самого отказа."""
        declared = bodylimit_mod.declared_length(request.headers)
        if declared is None or declared > DRAIN_MAX_BYTES:
            return
        try:
            async for _chunk in request.stream():
                pass
        except Exception:
            pass

    # Файл человека — на диск кусками, по мере прихода (охота 27.11.2026). Сервер — машина на
    # 964 МБ, общая с другими службами; файл до 50 МБ раньше держался в памяти целиком.
    async def _receive_to_disk(request: Request, d: Deps, owner: str) -> str:
        path = mailbox.staging_path(_blobs_root(d), owner)
        size = 0
        try:
            with open(path, "wb") as f:
                async for chunk in request.stream():
                    size += len(chunk)
                    if size > mailbox.MAX_BLOB:
                        raise mailbox.too_big()
                    f.write(chunk)
                    # Время файла — время последнего куска: уборка не тронет живую отправку.
                    f.flush()
        except ClientDisconnect:
            mailbox.discard(path)
            raise fail(400, "gone", t("Отправка остановилась — проверьте связь и попробуйте ещё раз."))
        except BaseException:
            mailbox.discard(path)
            raise
        return path

    def _spool_to_disk(src, d: Deps, owner: str) -> str:
        """Файл из разобранной формы — в каталог приёма, кусками; предел считается по ходу."""
        path = mailbox.staging_path(_blobs_root(d), owner)
        size = 0
        try:
            with open(path, "wb") as f:
                while True:
                    chunk = src.read(1 << 16)
                    if not chunk:
                        break
                    size += len(chunk)
                    if size > mailbox.MAX_BLOB:
                        raise mailbox.too_big()
                    f.write(chunk)
        except BaseException:
            mailbox.discard(path)
            raise
        return path

    def _file_response(path: str, media_type: str, headers: dict[str, str],
                       range_header: str | None = None, ranges: bool = False) -> Response:
        """Файл — с диска кусками, а не целиком в памяти (проверка рецензентами 27.11.2026).

        Ссылка `/d/…` открыта без входа: прежде двадцать медленных читателей одного файла на
        50 МБ держали в памяти гигабайт — больше, чем есть у машины. Файл открывается сразу:
        если его уберёт подтверждение или уборка, отдача, уже начатая, доходит до конца.
        """
        f = open(path, "rb")
        size = os.fstat(f.fileno()).st_size

        start, end, status = 0, size - 1, 200
        extra = {"Accept-Ranges": "bytes"} if ranges else {}
        if ranges and range_header:
            import re
            match = re.fullmatch(r"bytes=(\d{0,19})-(\d{0,19})", range_header.strip())
            try:
                if not match or not any(match.groups()) or not size:
                    raise ValueError()
                first, last = match.groups()
                if first:
                    start = int(first)
                    end = min(size - 1, int(last)) if last else size - 1
                else:
                    suffix = int(last)
                    if suffix <= 0:
                        raise ValueError()
                    start = max(0, size - suffix)
                if start >= size or start > end:
                    raise ValueError()
            except ValueError:
                f.close()
                return Response(status_code=416, headers={"Content-Range": f"bytes */{size}", **extra})
            status = 206
            extra["Content-Range"] = f"bytes {start}-{end}/{size}"
        length = max(0, end - start + 1)
        f.seek(start)

        def chunks():
            remaining = length
            while remaining:
                block = f.read(min(1 << 16, remaining))
                if not block:
                    return
                remaining -= len(block)
                yield block

        return StreamingResponse(chunks(), media_type=media_type, status_code=status,
                                 headers={**headers, **extra, "Content-Length": str(length)},
                                 background=BackgroundTask(f.close))

    def _commit_own(d: Deps, user_id: str, token: str, staged: str, commit, device_id: str | None = None):
        """Запись присланного своим — под замком человека, вместе с проверкой пропуска.

        «Удалить всё моё» берёт тот же замок, поэтому не проскакивает между проверкой и записью:
        ссылка не рождается после удаления (проверка рецензентами 27.11.2026). Идёт в потоке:
        запись в базу и на диск не держит цикл событий.
        """
        try:
            with mailbox.user_lock(user_id):
                conn = db.connect(d.settings.db_path)
                try:
                    if store.device_by_token(conn, token, d.now()) is None:
                        raise fail(401, "no_pass", t("Устройство не в аккаунте. Войдите заново."))
                    if device_id is not None and not store.device(conn, user_id, device_id):
                        raise fail(404, "no_device", t("Такого устройства в вашем круге нет."))
                finally:
                    conn.close()
                return commit()
        finally:
            mailbox.discard(staged)

    # Обещание «сутки» держится обходом, а не комментарием. Сторожа отдельным потоком не заводим —
    # тем же приёмом, что и просроченные входы: обход делает тот, кто кладёт новое. Дерево
    # обходится целиком, поэтому чаще раза в четверть часа не ходим.
    # Часы `d.now()` сюда не годятся: возраст файла читается с диска (`mtime`), а это другая
    # шкала — подставив в неё управляемое время стенда, обход снёс бы только что созданное.
    _swept = {"at": 0.0}

    def _sweep_blobs(d: Deps) -> None:
        now = time.time()
        if now - _swept["at"] < d.settings.sweep_every:
            return
        _swept["at"] = now
        mailbox.sweep(_blobs_root(d))

    @app.post("/mbx/{device_id}")
    async def mbx_push(
        device_id: str,
        request: Request,
        me: store.Caller = Depends(caller),
        conn: sqlite3.Connection = Depends(conn_of),
        d: Deps = Depends(deps),
    ):
        """Положить письмо в ящик СВОЕГО устройства: чужому в него не написать."""
        _sweep_blobs(d)
        if not store.device(conn, me.user_id, device_id):
            raise fail(404, "no_device", t("Такого устройства в вашем круге нет."))
        root = _blobs_root(d)
        try:
            with _one_more_upload(("own-person", me.user_id), MAX_IN_FLIGHT_PER_PERSON), \
                    _one_more_upload(("own", me.device_id)):
                try:
                    mailbox.guard_incoming(root, me.user_id, bodylimit_mod.declared_length(request.headers))
                except mailbox.Full:
                    await _drain(request)
                    raise
                staged = await _receive_to_disk(request, d, me.user_id)
                bid = await run_in_threadpool(
                    _commit_own, d, me.user_id, bearer(request), staged,
                    lambda: mailbox.push_file(root, me.user_id, device_id, staged), device_id,
                )
        except mailbox.Busy as e:
            await _drain(request)
            raise _busy(e)
        except mailbox.TooBig as e:
            raise fail(413, "too_big", t(str(e)))
        except mailbox.Full as e:
            raise fail(507, "full", t(str(e)))
        _arrived(me.user_id, device_id).set()
        return PlainTextResponse(bid, headers={"X-Blob-Id": bid})

    # Ожидание письма на сервере (#1400). Компьютер спрашивал ящик каждые 2 секунды: 43 200
    # запросов в сутки на одно устройство и журнал, почти целиком из них состоящий. С `wait`
    # ответ держится, пока письмо не придёт или не выйдет срок, — письмо уходит в тот же миг,
    # а пустых вопросов становится в десять раз меньше. Без `wait` ящик отвечает сразу, как
    # прежде: старый клиент ничего не замечает.
    #
    # Служба — один процесс, поэтому звонок о новом письме — событие в памяти. Ящик всё равно
    # перечитывается раз в секунду: звонок, пропущенный между проверкой и ожиданием, стоит
    # секунды, а не письма.
    #
    # Событие привязано к циклу, в котором его ждут; у службы цикл один, а у стенда тестов их
    # бывает несколько — поэтому цикл входит в ключ.
    _arrivals: dict[tuple[int, str, str], asyncio.Event] = {}

    def _arrived(user_id: str, device_id: str) -> asyncio.Event:
        key = (id(asyncio.get_running_loop()), user_id, device_id)
        return _arrivals.setdefault(key, asyncio.Event())

    @app.get("/mbx/{device_id}")
    async def mbx_pull(device_id: str, wait: int = 0, me: store.Caller = Depends(caller), d: Deps = Depends(deps)):
        root = _blobs_root(d)
        deadline = time.monotonic() + max(0, min(wait, MAX_MAILBOX_WAIT))
        arrived = _arrived(me.user_id, device_id)
        while True:
            arrived.clear()
            got = await run_in_threadpool(mailbox.pull_path, root, me.user_id, device_id)
            left = deadline - time.monotonic()
            if got or left <= 0:
                break
            try:
                await asyncio.wait_for(arrived.wait(), timeout=min(1.0, left))
            except asyncio.TimeoutError:
                pass
        if not got:
            return Response(status_code=204)
        bid, path = got
        try:
            return _file_response(path, "application/octet-stream", {"X-Blob-Id": bid})
        except FileNotFoundError:
            # Подтверждение успело раньше: письма уже нет — значит, и отдавать нечего.
            return Response(status_code=204)

    @app.post("/mbx/{device_id}/ack")
    def mbx_ack(device_id: str, blob: str = "", me: store.Caller = Depends(caller), d: Deps = Depends(deps)):
        """Письмо удаляется подтверждением, а не выдачей: на разрыве связи оно бы потерялось."""
        return {"acked": mailbox.ack(_blobs_root(d), me.user_id, device_id, blob)}

    @app.post("/d")
    async def drop_put(
        request: Request,
        me: store.Caller = Depends(caller),
        d: Deps = Depends(deps),
    ):
        _sweep_blobs(d)
        raw = request.headers.get("X-Drop-Name", "")
        try:
            name = base64.b64decode(raw).decode("utf-8") if raw else "file"
        except Exception:
            name = "file"
        mime = request.headers.get("X-Drop-Mime", "application/octet-stream")
        root = _blobs_root(d)
        try:
            with _one_more_upload(("own-person", me.user_id), MAX_IN_FLIGHT_PER_PERSON), \
                    _one_more_upload(("own", me.device_id)):
                try:
                    mailbox.guard_incoming(root, me.user_id, bodylimit_mod.declared_length(request.headers))
                except mailbox.Full:
                    await _drain(request)
                    raise
                staged = await _receive_to_disk(request, d, me.user_id)
                did = await run_in_threadpool(
                    _commit_own, d, me.user_id, bearer(request), staged,
                    lambda: mailbox.drop_put_file(root, me.user_id, staged, name, mime),
                )
        except mailbox.Busy as e:
            await _drain(request)
            raise _busy(e)
        except mailbox.TooBig as e:
            raise fail(413, "too_big", t(str(e)))
        except mailbox.Full as e:
            raise fail(507, "full", t(str(e)))
        return PlainTextResponse(did, headers={"X-Drop-Id": did})

    @app.get("/d/{drop_id}")
    def drop_get(drop_id: str, request: Request, raw: int = 0, d: Deps = Depends(deps)):
        """Открыто нарочно: ссылка и есть пропуск, и эти байты сервер видит (названная цена)."""
        got = mailbox.drop_find(_blobs_root(d), drop_id)
        if not got:
            return HTMLResponse(pages.drop_gone_page(), status_code=404)
        path, name, mime = got

        # Срок человек читает остатком, а не «сутками вообще» (#1388): считает его тот же,
        # кто присланное и сотрёт.
        left = mailbox.time_left(path)
        size = os.path.getsize(path)

        # Читать глазами имеет смысл только короткий текст; остальное в память не берётся.
        data = None
        if size <= MAX_READABLE_TEXT:
            with open(path, "rb") as f:
                data = f.read()

        # Присланный текст читается прямо со страницы, а не скачивается файлом. Point держал
        # текст в руках и отдавал его в худшей форме: браузер сохранял вложение, и прочитать
        # присланное можно было только открыв его чем-то ещё. `?raw=1` отдаёт тот же файл.
        if not raw and data is not None and _readable_text(mime, data):
            text = data.decode("utf-8")
            here = "/d/" + drop_id + "?raw=1"

            # Присланное показывается тем, что оно есть (#737): контакт — контактом, место —
            # картой. Файл никуда не делся и лежит рядом, для тех, кому нужен именно файл.
            if "BEGIN:VCARD" in text.upper():
                who, fields = _vcard_fields(text)
                return HTMLResponse(pages.drop_contact_page(who or name, fields, here, left))

            point = _geo_point(text)
            if point:
                return HTMLResponse(pages.drop_place_page(name, point, here, left))

            return HTMLResponse(pages.drop_text_page(name, text, here, left))

        # Снимок видно, запись слышно, файл хотя бы называет себя (#883). Раньше всё, кроме
        # текста, контакта и места, браузер молча качал: человек не знал ни что ему прислали,
        # ни сколько это весит, ни до когда живёт ссылка. `?raw=1` отдаёт сам файл.
        base = (mime or "").split(";")[0].strip().lower()
        here = "/d/" + drop_id + "?raw=1"
        if not raw and base.startswith("image/"):
            return HTMLResponse(pages.drop_image_page(name, here, _weight(size), left))
        with open(path, "rb") as stream:
            media = browser_media(name, base, stream.read(64))
        if not raw and media:
            return HTMLResponse(pages.drop_audio_page(name, here, media, _weight(size), left))
        if not raw:
            return HTMLResponse(
                pages.drop_file_page(name, here, _kind_word(mime, name), _weight(size), left)
            )

        quoted = urllib.parse.quote(name)
        try:
            return _file_response(path, media or mime, {"Content-Disposition": "attachment; filename*=UTF-8''" + quoted,
                "X-Content-Type-Options": "nosniff"}, request.headers.get("range"), ranges=True)
        except FileNotFoundError:
            return HTMLResponse(pages.drop_gone_page(), status_code=404)

    @app.post("/u/open")
    def inbox_open(request: Request, me: store.Caller = Depends(caller), d: Deps = Depends(deps)):
        _sweep_blobs(d)
        try:
            # Под замком человека: ящик не откроется под аккаунтом, удалённым мгновение назад.
            with mailbox.user_lock(me.user_id):
                conn = db.connect(d.settings.db_path)
                try:
                    if store.device_by_token(conn, bearer(request), d.now()) is None:
                        raise fail(401, "no_pass", t("Устройство не в аккаунте. Войдите заново."))
                finally:
                    conn.close()
                box = mailbox.inbox_open(_blobs_root(d), me.user_id)
        except mailbox.Full as e:
            raise fail(507, "full", t(str(e)))
        return {"box": box, "url": d.settings.public_url.rstrip("/") + "/u/" + box}

    @app.post("/u/{box_id}/close")
    def inbox_close(box_id: str, me: store.Caller = Depends(caller), d: Deps = Depends(deps)):
        """Дверь закрывается, когда в неё больше не ждут (#729)."""
        return {"closed": mailbox.inbox_close(_blobs_root(d), me.user_id, box_id)}

    @app.get("/u/{box_id}")
    def inbox_page(box_id: str, d: Deps = Depends(deps)):
        """Страница, на которой ЧУЖОЙ человек кладёт файл. Пропуска у него нет."""
        if not mailbox.inbox_find(_blobs_root(d), box_id):
            return HTMLResponse(pages.link_gone_page(), status_code=404)
        return HTMLResponse(
            pages.page(t("Отправить в Point"), _upload_form(box_id), head=upload_page.UPLOAD_HEAD)
        )

    @app.post("/u/{box_id}")
    async def inbox_accept(box_id: str, request: Request, d: Deps = Depends(deps)):
        root = _blobs_root(d)
        box = mailbox.inbox_find(root, box_id)
        if not box:
            return HTMLResponse(pages.link_gone_page(), status_code=404)

        # Страница шлёт только multipart: один файл или текст с именем. Другой вид тела разбор
        # формы держал бы в памяти целиком, а поле urlencoded ещё и копировал по кусочку
        # с квадратичной ценой (проверка рецензентами 27.11.2026).
        if not request.headers.get("content-type", "").lower().startswith("multipart/form-data"):
            return HTMLResponse(pages.nothing_to_send_page(), status_code=400)
        _root, owner = mailbox.box_owner(box)
        declared = bodylimit_mod.declared_length(request.headers)
        try:
            # Чужих отправок в один ящик — не больше трёх разом: разбор формы держит их в памяти
            # и во временных файлах, мимо всякого другого счёта. Счёт — по ящику, а не по
            # человеку: тот, кому дали одну ссылку, не закроет человеку остальные.
            with _one_more_upload(("receive", os.path.basename(box))):
                try:
                    # Объявлен размер всей формы, а с ней — обёртка: границы, заголовки частей.
                    mailbox.guard_incoming(
                        root, owner, None if declared is None else max(0, declared - FORM_ENVELOPE_BYTES),
                    )
                except mailbox.Full:
                    await _drain(request)
                    raise
                parser = _ReceiveFormParser(request.headers, request.stream(), max_files=1, max_fields=4)
                try:
                    form = await parser.parse()
                except StarletteHTTPException:
                    # Отказ прослойки предела (413 размер, 408 тишина) — его отдаёт обработчик отказов.
                    _close_parser_files(parser)
                    raise
                except ClientDisconnect:
                    # Чужой закрыл вкладку посреди отправки: отвечать некому, писать в журнал нечего.
                    _close_parser_files(parser)
                    return Response(status_code=400)
                except MultiPartException as e:
                    _close_parser_files(parser)
                    if "maximum size" in str(e):
                        return HTMLResponse(pages.too_big_page(t("Текст слишком длинный — пришлите его файлом.")), status_code=413)
                    return HTMLResponse(
                        pages.upload_failed_page(t("Сервер не принял отправку. Попробуйте ещё раз.")), status_code=400,
                    )
                except Exception:
                    # Битая форма от чужого (python-multipart бросает своё): страница, а не 500
                    # с трассой в журнале; временные файлы разбора закрываются сразу.
                    _close_parser_files(parser)
                    return HTMLResponse(
                        pages.upload_failed_page(t("Сервер не принял отправку. Попробуйте ещё раз.")), status_code=400,
                    )

                # Ссылку чаще всего дают ради куска текста — адреса, номера заказа, обрывка
                # переписки (#883). Он приходит текстом, а не выдуманным файлом: на той стороне
                # Point получает обычный текстовый объект.
                item = form.get("file")
                typed = (form.get("text") or "").strip() if isinstance(form.get("text"), str) else ""
                # Форма без скрипта шлёт пустое поле файла и тогда, когда файла нет: такое поле —
                # не файл. Прежде сохранялся пустой «file», а набранный текст терялся молча; поле
                # «file» строкой роняло разбор в 500.
                if not isinstance(item, StarletteUploadFile) or (not item.filename and not item.size):
                    item = None
                if item is None and not typed:
                    return HTMLResponse(pages.nothing_to_send_page(), status_code=400)
                if item is None:
                    # Контакт и место присылаются тем же полем, но своим именем и своим типом:
                    # на той стороне контакт должен стать контактом, а не «Текстом» (#916).
                    given = form.get("name")
                    given = given.strip() if isinstance(given, str) else ""
                    if "BEGIN:VCARD" in typed.upper():
                        name = given or t("Контакт") + ".vcf"
                        mime = "text/vcard; charset=utf-8"
                    else:
                        name = given or t("Текст")
                        mime = "text/plain; charset=utf-8"
                    await run_in_threadpool(mailbox.inbox_accept, box, typed.encode("utf-8"), name, mime)
                else:
                    name = getattr(item, "filename", "file") or "file"
                    mime = getattr(item, "content_type", "") or "application/octet-stream"
                    # Файл разбор формы уже держит на диске; копия идёт кусками, мимо памяти.
                    try:
                        staged = await run_in_threadpool(_spool_to_disk, item.file, d, owner)
                    finally:
                        await form.close()
                    await run_in_threadpool(mailbox.inbox_accept_file, box, staged, name, mime)
        except mailbox.Busy:
            await _drain(request)
            return HTMLResponse(
                pages.upload_failed_page(t("Сюда сейчас отправляют много — попробуйте через минуту.")),
                status_code=503, headers={"Retry-After": "30"},
            )
        except mailbox.Gone:
            return HTMLResponse(pages.link_gone_page(), status_code=404)
        except mailbox.TooBig as e:
            return HTMLResponse(pages.too_big_page(t(str(e))), status_code=413)
        except mailbox.Full:
            # Чужой человек место владельца освободить не может — и слова у него свои.
            return HTMLResponse(
                pages.too_big_page(t("Сюда сейчас не помещается — скажите об этом человеку, который дал ссылку.")),
                status_code=507,
            )
        return HTMLResponse(pages.sent_page())

    @app.get("/u/{box_id}/take")
    def inbox_take(box_id: str, me: store.Caller = Depends(caller), d: Deps = Depends(deps)):
        """Забрать присланное — уже под пропуском: ящик свой."""
        got = mailbox.inbox_take_path(_blobs_root(d), me.user_id, box_id)
        if not got:
            return Response(status_code=204)
        fid, path, name, mime = got
        try:
            return _file_response(path, mime, {
                "X-File-Id": fid,
                "X-File-Name": base64.b64encode(name.encode("utf-8")).decode("ascii"),
            })
        except FileNotFoundError:
            return Response(status_code=204)

    @app.post("/u/{box_id}/ack")
    def inbox_ack(box_id: str, request: Request, me: store.Caller = Depends(caller),
                  d: Deps = Depends(deps)):
        """«Файл дошёл» — только после этого он уходит из ящика."""
        fid = request.headers.get("X-File-Id", "")
        return {"acked": mailbox.inbox_ack(_blobs_root(d), me.user_id, box_id, fid)}

    return app
