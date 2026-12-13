import json
import os
import sqlite3
import threading
import time
from contextlib import contextmanager
from functools import lru_cache
from pathlib import Path

import numpy as np
import onnxruntime as ort
import sqlite_vec
from tokenizers import Tokenizer

DB = os.getenv("DB_FILE", "/data/trace.db")
MODEL = Path(os.getenv("MODEL_DIR", "/model"))
encoder = None
vector_ok = False
lock = threading.RLock()
encode_lock = threading.Lock()


def dump(value):
    return json.dumps(value, ensure_ascii=False)


@contextmanager
def db(write=False, vector=False):
    with lock:
        c = sqlite3.connect(DB, timeout=3)
        c.row_factory = sqlite3.Row
        try:
            if vector:
                c.enable_load_extension(True)
                try:
                    sqlite_vec.load(c)
                finally:
                    c.enable_load_extension(False)
            if write:
                c.execute("BEGIN IMMEDIATE")
            yield c
            c.commit()
        finally:
            c.close()


def rows(sql, args=()):
    with db() as c:
        return [dict(r) for r in c.execute(sql, args)]


def change(sql, args=()):
    with db(True) as c:
        return c.execute(sql, args).lastrowid


def init():
    global encoder, vector_ok
    with db() as c:
        c.executescript("""
          PRAGMA journal_mode=WAL;
          CREATE TABLE IF NOT EXISTS tasks (
            id INTEGER PRIMARY KEY, question TEXT, oid TEXT, created REAL, status TEXT, report TEXT,
            parent INTEGER, incident INTEGER, mode TEXT);
          CREATE TABLE IF NOT EXISTS steps (
            id INTEGER PRIMARY KEY, task INTEGER, ts REAL, tool TEXT, ms INTEGER, detail TEXT);
          CREATE INDEX IF NOT EXISTS task_steps ON steps(task,id);
          CREATE TABLE IF NOT EXISTS cards (
            id INTEGER PRIMARY KEY, task INTEGER, oid TEXT, title TEXT, cause TEXT, symptom TEXT,
            path TEXT, exclusions TEXT, state TEXT, created REAL, attempts INTEGER DEFAULT 0,
            retry REAL DEFAULT 0, reviewer TEXT);
          CREATE UNIQUE INDEX IF NOT EXISTS current_card ON cards(task) WHERE state!='withdrawn';
          CREATE TABLE IF NOT EXISTS incidents (
            id INTEGER PRIMARY KEY, opened REAL, status TEXT, oid TEXT, updated REAL, reviewed INTEGER DEFAULT 0);
          CREATE TABLE IF NOT EXISTS alerts (
            key TEXT PRIMARY KEY, incident INTEGER, name TEXT, service TEXT, start REAL, status TEXT, count INTEGER);
          CREATE TABLE IF NOT EXISTS subscriptions (recipient TEXT PRIMARY KEY, enabled INTEGER);
          INSERT OR IGNORE INTO subscriptions VALUES('oncall@example.invalid',1);
          CREATE TABLE IF NOT EXISTS outbox (
            id INTEGER PRIMARY KEY, incident INTEGER, phase TEXT, recipient TEXT, body TEXT,
            status TEXT, tries INTEGER DEFAULT 0, retry REAL DEFAULT 0, UNIQUE(incident,phase,recipient));
          UPDATE tasks SET status='queued' WHERE status='running';
          UPDATE outbox SET status='unknown' WHERE status='sending';
        """)
    try:
        with db(vector=True) as c:
            c.execute("CREATE VIRTUAL TABLE IF NOT EXISTS vectors USING vec0(id INTEGER PRIMARY KEY, embedding float[512], domain_id INTEGER, env_id INTEGER)")
        vector_ok = True
        tok = Tokenizer.from_file(str(MODEL / "tokenizer.json"))
        tok.enable_truncation(max_length=256)
        opt = ort.SessionOptions()
        opt.intra_op_num_threads = 1
        opt.inter_op_num_threads = 1
        opt.add_session_config_entry("session.intra_op.allow_spinning", "0")
        session = ort.InferenceSession(str(MODEL / "model_quantized.onnx"), opt, providers=["CPUExecutionProvider"])
        encoder = tok, session
    except Exception as error:
        print("Vector startup:", type(error).__name__, flush=True)


@lru_cache(maxsize=256)
def encode(text, query=False, window=0):
    if not encoder:
        raise RuntimeError("向量模型不可用")
    tok, session = encoder
    with encode_lock:
        item = tok.encode(("为这个句子生成表示以用于检索相关文章：" if query else "") + text)
        feeds = {"input_ids": [item.ids], "token_type_ids": [item.type_ids], "attention_mask": [item.attention_mask]}
        result = session.run(None, {k:np.asarray(v,dtype=np.int64) for k,v in feeds.items()})[0][0,0]
    norm = np.linalg.norm(result)
    if not np.isfinite(norm) or norm <= 0 or result.shape != (512,):
        raise ValueError("invalid embedding")
    return (result / norm).astype("<f4").tobytes()


def index():
    if not encoder:
        return
    for row in rows("SELECT * FROM cards WHERE state='pending' AND retry<=? ORDER BY id LIMIT 4",(time.time(),)):
        try:
            vec = encode(row["symptom"]+" "+row["title"]+" "+row["exclusions"])
            with db(True,True) as c:
                if c.execute("UPDATE cards SET state='ready' WHERE id=? AND state='pending'",(row["id"],)).rowcount:
                    c.execute("INSERT INTO vectors(id,embedding,domain_id,env_id) VALUES(?,?,1,1)",(row["id"],vec))
        except Exception:
            a=row["attempts"]
            change("UPDATE cards SET state=?,attempts=attempts+1,retry=? WHERE id=? AND state='pending'",
                   ("failed" if a>=3 else "pending",time.time()+[5,30,120,120][min(3,a)],row["id"]))


def search(text, oid=""):
    vec = encode(text, True, int(time.time()//600))
    with db(vector=True) as c:
        hits = c.execute("""SELECT id,distance FROM vectors WHERE embedding MATCH ? AND k=8
            AND domain_id=1 AND env_id=1 ORDER BY distance""",(vec,)).fetchall()
        available = {r["id"]: dict(r) for r in c.execute("""SELECT * FROM cards WHERE state='ready'
            AND oid!=? AND id IN (SELECT value FROM json_each(?))""",(oid,dump([x["id"] for x in hits])))}
        return [dict(available[x["id"]], score=round(1-x["distance"]**2/2,4))
                for x in hits if x["id"] in available][:3]


def revise(task, oid, data, reviewer, previous=None):
    with db(True,vector_ok) as c:
        if previous is not None:
            if not c.execute("UPDATE cards SET state='withdrawn' WHERE id=? AND task=? AND state!='withdrawn'",
                             (previous,task)).rowcount:
                raise ValueError("修订已失效")
            if vector_ok:
                c.execute("DELETE FROM vectors WHERE id=?",(previous,))
        if data:
            return c.execute("""INSERT INTO cards(task,oid,title,cause,symptom,path,exclusions,state,created,reviewer)
                VALUES(?,?,?,?,?,?,?,'pending',?,?)""",
                (task,oid,data["title"],data["cause"],data["symptom"],data["path"],data["exclusions"],
                 time.time(),reviewer)).lastrowid
