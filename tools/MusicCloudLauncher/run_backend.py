"""Run the same loopback Uvicorn service as start_backend_8010.bat."""

import logging
import re
from copy import deepcopy
from pathlib import Path

import uvicorn


HEALTH_REQUEST = "/openapi.json?musiccloud_launcher=1"
PRIVATE_QUERY = re.compile(
    r"([?&](?:token|access_token|refresh_token|api_key|apikey|key|appid)=)[^&\s]+",
    re.IGNORECASE,
)


class AccessLogFilter(logging.Filter):
    def filter(self, record):
        if not isinstance(record.args, tuple) or len(record.args) != 5:
            return True
        client, method, target, protocol, status = record.args
        if method == "GET" and target == HEALTH_REQUEST and status == 200:
            return False
        target = PRIVATE_QUERY.sub(r"\1[已隐藏]", target)
        record.args = (client, method, target, protocol, status)
        return True


if __name__ == "__main__":
    log_config = deepcopy(uvicorn.config.LOGGING_CONFIG)
    log_config["filters"] = {"musiccloud_access": {"()": AccessLogFilter}}
    log_config["handlers"]["access"]["filters"] = ["musiccloud_access"]
    backend = Path(__file__).resolve().parents[2] / "backend"
    uvicorn.run(
        "main:app", app_dir=str(backend), host="127.0.0.1", port=8010,
        log_config=log_config, use_colors=False,
    )
