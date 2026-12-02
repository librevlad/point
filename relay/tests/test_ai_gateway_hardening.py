import io
import json
import threading
from concurrent.futures import ThreadPoolExecutor

from point_server import ai


def answer(text="ok"):
    return json.dumps({"choices": [{"message": {"content": text}}]}).encode()


def test_gateway_rejects_unusable_choices():
    for body in (b'{"choices":[null]}', b'{"choices":[{}]}',
                 b'{"choices":[{"message":{"content":null}}]}', answer("  ")):
        assert not ai.answered(body)
    assert ai.answered(answer())


def test_oversized_response_falls_back_without_reading_unbounded_body():
    calls = []

    class BoundedResponse(io.BytesIO):
        def read(self, n=-1):
            assert n == ai.MAX_RESPONSE_BYTES + 1
            return super().read(n)

    def opener(req, timeout):
        calls.append(req.full_url)
        return BoundedResponse(b"x" * (ai.MAX_RESPONSE_BYTES + 20) if len(calls) == 1 else answer())

    gateway = ai.HttpAiGateway(ai.upstreams("g", "c", "account"), opener)
    assert gateway.ask([], 10) == (200, answer(), "cloudflare")
    assert len(calls) == 2


def test_gateway_global_parallel_limit_and_recovery():
    entered = threading.Barrier(ai.MAX_IN_FLIGHT + 1)
    release = threading.Event()

    def opener(req, timeout):
        entered.wait(timeout=5)
        assert release.wait(timeout=5)
        return io.BytesIO(answer())

    gateway = ai.HttpAiGateway(ai.upstreams("g", "", ""), opener)
    with ThreadPoolExecutor(max_workers=ai.MAX_IN_FLIGHT) as pool:
        futures = [pool.submit(gateway.ask, [], 10) for _ in range(ai.MAX_IN_FLIGHT)]
        try:
            entered.wait(timeout=5)
            assert gateway.ask([], 10) == (503, b"", "")
        finally:
            release.set()
        assert all(f.result(timeout=5)[0] == 200 for f in futures)
    gateway.opener = lambda req, timeout: io.BytesIO(answer())
    assert gateway.ask([], 10)[0] == 200


def test_timeout_budget_shared_between_providers(monkeypatch):
    times = iter([0, 0, 61])
    monkeypatch.setattr(ai.time, "monotonic", lambda: next(times))
    calls = []

    def opener(req, timeout):
        calls.append(timeout)
        return io.BytesIO(answer())

    gateway = ai.HttpAiGateway(ai.upstreams("g", "c", "account"), opener)
    assert gateway.ask([], 10) == (504, b"", "")
    assert calls == [ai.TIMEOUT_SECONDS]
