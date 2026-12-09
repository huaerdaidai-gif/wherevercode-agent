"""Durable, scoped supervision cursors with compare-and-swap updates."""
import sqlite3

class Checkpoints:
    def __init__(self, path):
        self.db = sqlite3.connect(path, timeout=5)
        self.db.execute('CREATE TABLE IF NOT EXISTS mcp_checkpoint (scope TEXT NOT NULL, stream TEXT NOT NULL, seq INTEGER NOT NULL, PRIMARY KEY(scope,stream))')
        self.db.commit()

    def close(self):
        self.db.close()

    @staticmethod
    def validate(scope, stream, seq):
        if any(not isinstance(x, str) or not x.strip() for x in (scope, stream)):
            raise ValueError('scope and stream required')
        if type(seq) is not int or not 0 <= seq <= 2**63-1:
            raise ValueError('invalid cursor')

    def read(self, scope, stream):
        self.validate(scope, stream, 0)
        row = self.db.execute('SELECT seq FROM mcp_checkpoint WHERE scope=? AND stream=?', (scope, stream)).fetchone()
        return row[0] if row else 0

    def advance(self, scope, stream, expected, delivered):
        self.validate(scope, stream, expected)
        self.validate(scope, stream, delivered)
        if delivered < expected:
            raise ValueError('cursor regression')
        with self.db:
            self.db.execute('INSERT OR IGNORE INTO mcp_checkpoint VALUES (?,?,0)', (scope, stream))
            return self.db.execute('UPDATE mcp_checkpoint SET seq=? WHERE scope=? AND stream=? AND seq=?', (delivered, scope, stream, expected)).rowcount == 1
