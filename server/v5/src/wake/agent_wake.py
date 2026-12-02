import hashlib
import hmac
import json
import os
import re
import secrets
import sqlite3
import threading
import time
import urllib.error
import urllib.request
from typing import Callable, Optional

SCHEMA = 3
EVENT_KINDS = ("dispatch", "mention", "review", "rework")
HELD_STATES = ("leased", "transport_accepted", "unknown")
TERMINAL_STATES = ("completed", "not_started", "abandoned", "lease_expired", "rejected")
# Source content omitted from planning trace; actual file was prepared locally and read back below.
