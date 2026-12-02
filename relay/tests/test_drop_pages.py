"""
Страницы drop — единственная поверхность Point, которую видит чужой человек (#883).

Без установленного приложения, часто с телефона, часто первый раз в жизни. Для него эти
страницы и есть Point целиком: он должен понять, что ему прислали, что сейчас произойдёт и
до когда живёт ссылка.
"""
import base64


def _drop(point, name, mime, data):
    # Имя едет base64: в заголовке HTTP кириллице места нет.
    me = point.sign_in(sub="dropper-" + str(abs(hash(name)) % 10000))
    put = point.as_device(
        me["device_token"], "POST", "/d",
        content=data,
        headers={
            "X-Drop-Name": base64.b64encode(name.encode("utf-8")).decode("ascii"),
            "X-Drop-Mime": mime,
        },
    )
    assert put.status_code == 200, put.text
    return put.headers["X-Drop-Id"]


def _fields(values: dict) -> dict:
    """Поля формы — multipart, как шлёт их страница приёма (FormData), а не urlencoded."""
    return {k: (None, v) for k, v in values.items()}


def test_снимок_виден_на_странице_а_не_качается_вслепую(point):
    """Раньше браузер молча качал файл, о котором человек ничего не знал."""
    did = _drop(point, "чек.jpg", "image/jpeg", b"\xff\xd8\xff\xe0" + b"x" * 2048)

    got = point.client.get("/d/" + did)

    assert got.status_code == 200
    assert "text/html" in got.headers["content-type"]
    assert "<img" in got.text, "снимок не показан"
    assert "?raw=1" in got.text, "скачивание пропало"
    assert "работает ещё" in got.text, "не сказано, сколько у человека осталось времени"


def test_запись_слышно_прямо_на_странице(point):
    """Голосовое — самое частое, чем делятся ссылкой, и самое бесполезное вложением."""
    did = _drop(point, "голосовое.m4a", "audio/mp4", b"\x00\x00\x00\x20ftypM4A " + b"x" * 512)

    got = point.client.get("/d/" + did)

    assert got.status_code == 200
    assert "<audio" in got.text, "запись нельзя послушать"
    assert "controls" in got.text


def test_файл_называет_себя_до_скачивания(point):
    """PDF показать нельзя — но человек должен знать, что ему прислали и сколько это весит."""
    did = _drop(point, "Договор-2026.pdf", "application/pdf", b"%PDF-1.7" + b"x" * (300 * 1024))

    got = point.client.get("/d/" + did)

    assert got.status_code == 200
    assert "Договор-2026.pdf" in got.text
    assert "PDF" in got.text, "вид присланного не назван"
    assert "КБ" in got.text or "МБ" in got.text, "вес не назван"
    assert "не ждали эту ссылку" in got.text, "нет предупреждения о неожиданной ссылке"


def test_сам_файл_по_прежнему_отдаётся_по_raw(point):
    """Страница не отменяет скачивание — она делает его вторым шагом."""
    body = b"%PDF-1.7" + b"x" * 1024
    did = _drop(point, "счёт.pdf", "application/pdf", body)

    got = point.client.get("/d/" + did + "?raw=1")

    assert got.status_code == 200
    assert got.content == body
    assert "attachment" in got.headers["content-disposition"]


def test_текст_по_прежнему_читается_страницей(point):
    """То, что уже работало, должно продолжать работать."""
    did = _drop(point, "заказ.txt", "text/plain", "Заказ 4417, забрать до 19:00".encode("utf-8"))

    got = point.client.get("/d/" + did)

    assert "Заказ 4417" in got.text
    assert "Скопировать" in got.text


def test_текст_можно_отправить_через_ссылку_приёма(point):
    """Ссылку чаще всего дают ради куска текста — адреса, номера заказа, обрывка переписки."""
    me = point.sign_in(sub="textsender")
    box = point.as_device(me["device_token"], "POST", "/u/open").json()["box"]

    sent = point.client.post("/u/" + box, files=_fields({"text": "Крещатик 22, забрать до 19:00"}))

    assert sent.status_code == 200, sent.text
    got = point.as_device(me["device_token"], "GET", "/u/" + box + "/take")
    assert got.status_code == 200
    assert "Крещатик 22".encode("utf-8") in got.content


def test_на_странице_приёма_есть_вкладка_текста(point):
    me = point.sign_in(sub="texttab")
    box = point.as_device(me["device_token"], "POST", "/u/open").json()["box"]

    html = point.client.get("/u/" + box).text

    assert "Текст" in html, "отправить текст нечем"
    assert "textarea" in html


def test_пустая_отправка_говорит_про_себя_а_не_про_размер(point):
    """Раньше на «ничего не выбрано» отвечали страницей про размер файла."""
    me = point.sign_in(sub="emptysend")
    box = point.as_device(me["device_token"], "POST", "/u/open").json()["box"]

    sent = point.client.post("/u/" + box, files=_fields({"text": "   "}))

    assert sent.status_code == 400
    assert "нечего отправлять" in sent.text
    assert "МБ" not in sent.text, "чужая причина про размер"


def test_ссылка_видна_на_тёмном_фоне(point):
    """
    Обычная ссылка на странице красилась браузером в свой тёмно-синий (#0000EE), а фон
    страниц — почти чёрный: «Открыть в картах» и «Скачать файлом» человек едва различал
    (ревью страниц 02.09.2026). У ссылки должен быть свой цвет, не браузерный.
    """
    did = _drop(point, "склад.txt", "text/plain", "50.4501, 30.5234".encode("utf-8"))

    got = point.client.get("/d/" + did)

    assert "main a:not(.go){color:" in got.text, "ссылке не задан свой цвет — её не видно"


def test_каждая_страница_говорит_что_человеку_прислали(point):
    """
    Три страницы из шести показывали присланное значение заголовком: чужой человек
    открывал ссылку и видел «АНДРІЯЩЕНКО Артур» или «Заметка.txt» — без единого слова
    о том, что произошло (ревью страниц 02.09.2026, Grok). Снимок, запись и файл всегда
    говорили «Вам прислали …» — теперь так говорят все.
    """
    cases = [
        ("контакт.vcf", "text/vcard", b"BEGIN:VCARD\nFN:Artur\nTEL:+380665262706\nEND:VCARD"),
        ("заметка.txt", "text/plain", "Накладная № 1187".encode("utf-8")),
    ]
    for name, mime, data in cases:
        did = _drop(point, name, mime, data)

        got = point.client.get("/d/" + did)

        assert "Вам прислали" in got.text, f"страница «{name}» не говорит, что прислали"


def test_страница_называет_себя_чужому_человеку(point):
    """Незнакомая ссылка, телефон, первый раз в жизни — и ни одного признака, что это за сервис.

    Чужой человек видел только карточку с файлом и решал вопрос доверия ни на чём. Имя сервиса и
    дверь к обещанию о данных стоят на каждой странице, включая те, что он видит первыми (#1388).
    """
    did = _drop(point, "договор.pdf", "application/pdf", b"%PDF-1.4" + b"x" * 900)
    me = point.sign_in(sub="brand-check")
    box = point.as_device(me["device_token"], "POST", "/u/open").json()["box"]

    for path in ("/d/" + did, "/privacy", "/u/" + box):
        got = point.client.get(path)
        assert got.status_code == 200, path
        assert "<b>Point</b>" in got.text, "страница не называет себя: " + path
        assert 'href="/privacy"' in got.text, "некуда пойти проверить: " + path


def test_предупреждение_стоит_раньше_кнопки_скачивания(point):
    """Ссылку могли переслать дальше, чем рассчитывал хозяин.

    Большая кнопка первой тянула палец раньше, чем человек успевал прочитать предупреждение.
    Порядок обратный: что прислали и до когда → «не ждали — не скачивайте» → «Скачать» (#1388).
    """
    did = _drop(point, "договор.pdf", "application/pdf", b"%PDF-1.4" + b"x" * 900)

    text = point.client.get("/d/" + did).text

    warn = text.index("не скачивайте файл")
    button = text.index("download>Скачать")
    assert warn < button, "кнопка тянет палец раньше, чем человек прочитал предупреждение"


def test_срок_назван_остатком_а_не_сутками_вообще(point):
    """Сутки от чего? Ссылку могли переслать через двадцать часов после того, как её создали."""
    did = _drop(point, "чек.jpg", "image/jpeg", b"\xff\xd8\xff\xe0" + b"x" * 2048)

    text = point.client.get("/d/" + did).text

    assert "работает ещё 23 часа" in text, "остаток не назван: " + text[-200:]
    assert "живёт сутки" not in text, "прежнее «сутки вообще» вернулось"

def test_media_from_header_and_range(point):
    body = b"\x00\x00\x00\x20ftypM4A " + b"x" * 512
    for mime in ("application/octet-stream", "video/mp4"):
        did = _drop(point, "voice.m4a", mime, body)
        url = "/d/" + did
        assert "<audio" in point.client.get(url).text
        raw = point.client.get(url + "?raw=1", headers={"Range": "bytes=4-11"})
        assert raw.status_code == 206
        assert raw.content == body[4:12]
        assert raw.headers["content-range"] == f"bytes 4-11/{len(body)}"
        assert raw.headers["content-type"] == "audio/mp4"
        assert point.client.get(url+"?raw=1", headers={"Range": "bytes=-5"}).content == body[-5:]
        assert point.client.get(url+"?raw=1", headers={"Range": "bytes=99999-"}).status_code == 416
        assert point.client.get(url+"?raw=1", headers={"Range": "bytes=0-"}).content == body
    for name, mime, header in [
        ("video.mp4", "application/octet-stream", b"\x00\x00\x00\x20ftypisom"),
        ("video.webm", "application/octet-stream", b"\x1a\x45\xdf\xa3"),
        ("video.mov", "video/quicktime", b"\x00\x00\x00\x20ftypqt  "),
    ]:
        did = _drop(point, name, mime, header + b"x"*512)
        page = point.client.get("/d/"+did).text
        assert "<video" in page and "playsinline" in page
    did = _drop(point, "unsupported.amr", "audio/amr", b"#!AMR\n" + b"x"*512)
    assert "<audio" not in point.client.get("/d/"+did).text
