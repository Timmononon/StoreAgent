"""Send OpenAI-compatible requests to the public HTTPS origin bound to a credential."""

from __future__ import annotations

import asyncio
from urllib.parse import urlsplit

import httpx
from pydantic import SecretStr

from backend.web_research.url_policy import (
    SystemWebDnsResolver,
    WebUrlPolicy,
    WebUrlPolicyError,
)


# The resolver bounds outstanding DNS work across users. It opens no clients on import.
policy = WebUrlPolicy(
    SystemWebDnsResolver(), allowed_scheme_ports={"https": frozenset({443})}
)


def connection_base_url(value: str) -> str:
    if "?" in value or "#" in value:
        raise ValueError("Model address cannot contain a query or fragment")
    return policy.resolve(value.strip()).canonical_url.rstrip("/")


def _pin(request: httpx.Request, host: str, credential: SecretStr) -> httpx.Request:
    if request.url.host != host:
        raise httpx.ConnectError(
            "Model request left its configured origin", request=request
        )
    try:
        target = policy.resolve(str(request.url))
    except WebUrlPolicyError:
        raise httpx.ConnectError(
            "Model endpoint is unavailable or outside the public HTTPS policy",
            request=request,
        ) from None
    # The provider SDK may merge server-level custom headers from its environment.
    # Forward only the request body metadata and the credential bound to this origin.
    headers = {
        k: v
        for k, v in request.headers.items()
        if k
        in {
            "accept",
            "content-type",
            "content-length",
            "transfer-encoding",
            "content-encoding",
        }
    }
    headers.update(
        {
            "host": target.authority,
            "authorization": "Bearer " + credential.get_secret_value(),
        }
    )
    return httpx.Request(
        request.method,
        request.url.copy_with(host=target.pinned_addresses[0]),
        headers=headers,
        stream=request.stream,
        extensions={**request.extensions, "sni_hostname": target.host},
    )


class _SyncTransport(httpx.HTTPTransport):
    def __init__(self, host: str, credential: SecretStr):
        super().__init__(
            trust_env=False, limits=httpx.Limits(max_keepalive_connections=0)
        )
        self.host = host
        self.credential = credential

    def handle_request(self, request: httpx.Request) -> httpx.Response:
        return super().handle_request(_pin(request, self.host, self.credential))


class _AsyncTransport(httpx.AsyncHTTPTransport):
    def __init__(self, host: str, credential: SecretStr):
        super().__init__(
            trust_env=False, limits=httpx.Limits(max_keepalive_connections=0)
        )
        self.host = host
        self.credential = credential

    async def handle_async_request(self, request: httpx.Request) -> httpx.Response:
        pinned = await asyncio.to_thread(_pin, request, self.host, self.credential)
        return await super().handle_async_request(pinned)


def connection_clients(
    base_url: str, timeout: float, credential: SecretStr
) -> tuple[httpx.Client, httpx.AsyncClient]:
    host = urlsplit(base_url).hostname
    if not host:
        raise ValueError("Missing model hostname")
    return (
        httpx.Client(
            transport=_SyncTransport(host, credential),
            trust_env=False,
            follow_redirects=False,
            timeout=timeout,
        ),
        httpx.AsyncClient(
            transport=_AsyncTransport(host, credential),
            trust_env=False,
            follow_redirects=False,
            timeout=timeout,
        ),
    )
