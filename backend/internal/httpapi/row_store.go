package httpapi

import (
	"bytes"
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/url"
	"os"
	"path/filepath"
	"slices"

	_ "modernc.org/sqlite"
)

// The private directory belongs to one space and a single serving process. SQLite's
// default rollback journal keeps a committed generation recoverable after power loss.
type rowStore struct{ *sql.DB }
type sqlReader interface {
	Query(string, ...any) (*sql.Rows, error)
	QueryRow(string, ...any) *sql.Row
}
type sqlWriter interface {
	Exec(string, ...any) (sql.Result, error)
}

const rowSchema = `
CREATE TABLE meta(format TEXT NOT NULL, identity TEXT NOT NULL);
CREATE TABLE records (
 seq INTEGER PRIMARY KEY AUTOINCREMENT,
 kind TEXT NOT NULL, data TEXT NOT NULL CHECK(json_valid(data)),
 bot TEXT GENERATED ALWAYS AS (json_extract(data,'$.botId')) STORED NOT NULL,
 session TEXT GENERATED ALWAYS AS (coalesce(json_extract(data,'$.sessionId'),'')) STORED NOT NULL,
 id TEXT GENERATED ALWAYS AS (coalesce(json_extract(data,'$.id'),'')) STORED NOT NULL,
 state TEXT GENERATED ALWAYS AS (coalesce(json_extract(data,'$.status'),json_extract(data,'$.replyStatus'),'')) STORED NOT NULL,
 UNIQUE(kind,bot,session,id)
);
CREATE UNIQUE INDEX message_id ON records(bot,id) WHERE kind='message';
CREATE INDEX scope_page ON records(kind,bot,session,seq);
CREATE INDEX type_page ON records(kind,seq);
CREATE INDEX owner_rows ON records(bot);
CREATE INDEX active_rows ON records(kind,state,seq);
CREATE INDEX shared_memories ON records(kind,seq) WHERE kind='memory' AND json_extract(data,'$.shared')=1 AND json_extract(data,'$.text')!='';
CREATE INDEX live_memories ON records(bot,seq) WHERE kind='memory' AND json_extract(data,'$.text')!='';
`

func connectRows(path string) (*sql.DB, error) {
	abs, err := filepath.Abs(path)
	if err != nil {
		return nil, err
	}
	u := url.URL{Scheme: "file", Path: abs, RawQuery: "mode=rw&_pragma=busy_timeout(5000)&_pragma=temp_store(FILE)"}
	db, err := sql.Open("sqlite", u.String())
	if err == nil {
		db.SetMaxOpenConns(1)
	}
	return db, err
}

func syncDirectory(dir string) error {
	f, e := os.Open(dir)
	if e != nil {
		return e
	}
	defer f.Close()
	return f.Sync()
}

// Generation evidence lives outside the live database pair, so restoring only
// stale JSON (or moving the DB and its adjacent seal) cannot trigger import.
func readGeneration(path string) ([]byte, error) {
	info, e := os.Lstat(path)
	if e != nil {
		return nil, e
	}
	if !info.Mode().IsRegular() || info.Mode().Perm()&0077 != 0 || info.Size() != 32 {
		return nil, errors.New("invalid database generation marker")
	}
	return os.ReadFile(path)
}
func generationDir(dir string) (string, error) {
	path := filepath.Join(dir, ".abu-generations")
	e := os.Mkdir(path, 0700)
	if e == nil {
		return path, syncDirectory(dir)
	}
	if !os.IsExist(e) {
		return "", e
	}
	info, e := os.Lstat(path)
	if e != nil {
		return "", e
	}
	if !info.IsDir() || info.Mode().Perm()&0077 != 0 {
		return "", errors.New("invalid storage generation directory")
	}
	return path, nil
}

// A verified temp database is published without overwriting an existing generation.
// The seal prevents loss of the database from silently reimporting stale JSON.
func openRows(legacy, format string, migrate func(*sql.Tx) error) (*rowStore, error) {
	path := legacy + ".sqlite"
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0700); err != nil {
		return nil, err
	}
	sealPath := path + ".ready"
	seal, sealErr := readGeneration(sealPath)
	if sealErr != nil && !os.IsNotExist(sealErr) {
		return nil, sealErr
	}
	ledger, e := generationDir(dir)
	if e != nil {
		return nil, e
	}
	marker := filepath.Join(ledger, filepath.Base(legacy))
	prior, priorErr := readGeneration(marker)
	if priorErr != nil && !os.IsNotExist(priorErr) {
		return nil, priorErr
	}
	info, err := os.Lstat(path)
	if os.IsNotExist(err) && os.IsNotExist(sealErr) && os.IsNotExist(priorErr) {
		if info, e := os.Lstat(legacy); e == nil && !info.Mode().IsRegular() {
			return nil, errors.New("invalid legacy storage file")
		} else if e != nil && !os.IsNotExist(e) {
			return nil, e
		}
		f, e := os.CreateTemp(dir, ".sqlite-import-*")
		if e != nil {
			return nil, e
		}
		tmp := f.Name()
		defer os.Remove(tmp)
		if e = f.Close(); e != nil {
			return nil, e
		}
		db, e := connectRows(tmp)
		if e != nil {
			return nil, e
		}
		e = transaction(db, func(tx *sql.Tx) error {
			if _, e := tx.Exec(rowSchema); e != nil {
				return e
			}
			var identity [16]byte
			if _, e := rand.Read(identity[:]); e != nil {
				return e
			}
			if _, e := tx.Exec("INSERT INTO meta VALUES(?,?)", format, hex.EncodeToString(identity[:])); e != nil {
				return e
			}
			return migrate(tx)
		})
		closeErr := db.Close()
		if e != nil {
			return nil, e
		}
		if closeErr != nil {
			return nil, closeErr
		}
		if e = os.Link(tmp, path); e != nil {
			return nil, e
		}
		if e = syncDirectory(dir); e != nil {
			return nil, e
		}
	} else if err != nil {
		return nil, err
	} else if !info.Mode().IsRegular() || info.Mode().Perm()&0077 != 0 {
		return nil, errors.New("database needs a private regular file")
	}
	db, err := connectRows(path)
	if err != nil {
		return nil, err
	}
	ok := false
	defer func() {
		if !ok {
			db.Close()
		}
	}()
	var got, id string
	if err = db.QueryRow("SELECT format,identity FROM meta").Scan(&got, &id); err != nil {
		return nil, err
	}
	if got != format || len(id) != 32 || sealErr == nil && !bytes.Equal(seal, []byte(id)) || priorErr == nil && !bytes.Equal(prior, []byte(id)) {
		return nil, errors.New("unexpected database generation")
	}
	if os.IsNotExist(sealErr) {
		f, e := os.CreateTemp(dir, ".sqlite-seal-*")
		if e != nil {
			return nil, e
		}
		defer os.Remove(f.Name())
		_, e = f.WriteString(id)
		if e == nil {
			e = f.Sync()
		}
		e = errors.Join(e, f.Close())
		if e != nil {
			return nil, e
		}
		if e = os.Link(f.Name(), sealPath); e != nil {
			return nil, e
		}
		if e = syncDirectory(dir); e != nil {
			return nil, e
		}
	}
	if os.IsNotExist(priorErr) {
		if e := os.Link(sealPath, marker); e != nil {
			return nil, e
		}
		if e := syncDirectory(ledger); e != nil {
			return nil, e
		}
	}
	ok = true
	return &rowStore{db}, nil
}
func transaction(db *sql.DB, fn func(*sql.Tx) error) error {
	tx, e := db.Begin()
	if e != nil {
		return e
	}
	defer tx.Rollback()
	if e = fn(tx); e != nil {
		return e
	}
	return tx.Commit()
}

func insertRows[T any](tx *sql.Tx, kind string, rows []T) error {
	for _, row := range rows {
		b, e := json.Marshal(row)
		if e != nil {
			return e
		}
		if _, e = tx.Exec("INSERT INTO records(kind,data) VALUES(?,?)", kind, string(b)); e != nil {
			return e
		}
	}
	// Compare every migrated payload in insertion order, not just the number of rows.
	rs, e := tx.Query("SELECT data FROM records WHERE kind=? ORDER BY seq", kind)
	if e != nil {
		return e
	}
	defer rs.Close()
	i := 0
	for rs.Next() {
		var b []byte
		if e = rs.Scan(&b); e != nil {
			return e
		}
		if i >= len(rows) {
			return errors.New("migration count mismatch")
		}
		want, e := json.Marshal(rows[i])
		if e != nil || !bytes.Equal(want, b) {
			return errors.New("migration content mismatch")
		}
		i++
	}
	if i != len(rows) {
		return errors.New("incomplete migration")
	}
	return rs.Err()
}
func putRow(w sqlWriter, kind string, v any) error {
	b, e := json.Marshal(v)
	if e != nil {
		return e
	}
	_, e = w.Exec("INSERT INTO records(kind,data) VALUES(?,?) ON CONFLICT(kind,bot,session,id) DO UPDATE SET data=excluded.data", kind, string(b))
	return e
}
func readRows[T any](r sqlReader, where string, args ...any) ([]T, error) {
	return queryRows[T](r, "SELECT data FROM records WHERE "+where, args...)
}
func queryRows[T any](r sqlReader, query string, args ...any) ([]T, error) {
	rs, e := r.Query(query, args...)
	if e != nil {
		return nil, e
	}
	defer rs.Close()
	out := []T{}
	for rs.Next() {
		var raw []byte
		var v T
		if e = rs.Scan(&raw); e != nil {
			return nil, e
		}
		if e = decodeRow(raw, &v); e != nil {
			return nil, e
		}
		out = append(out, v)
	}
	return out, rs.Err()
}
func readOne[T any](r sqlReader, where string, args ...any) (T, error) {
	var raw []byte
	var v T
	e := r.QueryRow("SELECT data FROM records WHERE "+where, args...).Scan(&raw)
	if e == nil {
		e = decodeRow(raw, &v)
	}
	return v, e
}
func scopedPage[T any](db *rowStore, kind, bot, session, before string, limit int) ([]T, error) {
	q := "kind=? AND bot=? AND session=?"
	args := []any{kind, bot, session}
	if before != "" {
		var seq int64
		if e := db.QueryRow("SELECT seq FROM records WHERE "+q+" AND id=?", kind, bot, session, before).Scan(&seq); e != nil {
			return nil, e
		}
		q += " AND seq<?"
		args = append(args, seq)
	}
	rows, e := readRows[T](db, q+" ORDER BY seq DESC LIMIT ?", append(args, limit)...)
	slices.Reverse(rows)
	return rows, e
}

// Use SQLite's file-backed temporary table for rollback, not a Go slice proportional
// to an entire role's history. Bot deletion is serialized; recovery rolls forward.
func (db *rowStore) purge(bot string) (func() error, int, string) {
	err := transaction(db.DB, func(tx *sql.Tx) error {
		if _, e := tx.Exec("DROP TABLE IF EXISTS temp.purged"); e != nil {
			return e
		}
		if _, e := tx.Exec("CREATE TEMP TABLE purged AS SELECT seq,kind,data FROM records WHERE bot=?", bot); e != nil {
			return e
		}
		_, e := tx.Exec("DELETE FROM records WHERE bot=?", bot)
		return e
	})
	if err != nil {
		return nil, 503, "storage_unavailable"
	}
	return func() error {
		return transaction(db.DB, func(tx *sql.Tx) error {
			if _, e := tx.Exec("INSERT INTO records(seq,kind,data) SELECT seq,kind,data FROM temp.purged"); e != nil {
				return e
			}
			_, e := tx.Exec("DROP TABLE temp.purged")
			return e
		})
	}, 0, ""
}
func (db *rowStore) FinishBotPurge() error {
	_, e := db.Exec("DROP TABLE IF EXISTS temp.purged")
	return e
}
func (db *rowStore) recoverRows(kind string, fn func([]byte) (any, error)) error {
	return transaction(db.DB, func(tx *sql.Tx) error {
		rows, e := readRows[json.RawMessage](tx, "kind=? AND state='running'", kind)
		if e != nil {
			return e
		}
		for _, raw := range rows {
			v, e := fn(raw)
			if e != nil {
				return e
			}
			if e = putRow(tx, kind, v); e != nil {
				return e
			}
		}
		return nil
	})
}

// Walk distinct owners via index seeks (not DISTINCT over every historical row).
func (db *rowStore) checkOwners(bots *Bots) error {
	last := ""
	for {
		var id string
		e := db.QueryRow("SELECT bot FROM records WHERE bot>? ORDER BY bot LIMIT 1", last).Scan(&id)
		if errors.Is(e, sql.ErrNoRows) {
			return nil
		}
		if e != nil {
			return e
		}
		if _, ok := bots.lookup(id); !ok {
			return errors.New("database references an unknown role")
		}
		last = id
	}
}

// Grants and shared memories are authorization-bearing. As for the legacy import,
// reject non-canonical fields, duplicates, nulls and impossible states before use.
func decodeRow(raw []byte, dst any) error {
	if e := json.Unmarshal(raw, dst); e != nil {
		return e
	}
	switch v := dst.(type) {
	case *collabGrant:
		if v.Revision < 1 || v.Revision > maxBotRevision || v.Enabled != (v.Revision%2 == 1) {
			return errors.New("invalid collaboration grant")
		}
	case *savedMemory:
		if v.Revision < 1 || v.Revision > maxBotRevision || !taskIDPattern.MatchString(v.ID) ||
			(v.Text == "" && (v.Shared || v.Revision < 2 || v.CreationHash != "")) ||
			(v.Text != "" && (!boundedText(v.Text, 512) || !validCreationHash(v.CreationHash))) {
			return errors.New("invalid memory record")
		}
	default:
		return nil
	}
	canonical, e := json.Marshal(dst)
	if e != nil || !bytes.Equal(canonical, raw) {
		return errors.New("invalid authorization record")
	}
	return nil
}
