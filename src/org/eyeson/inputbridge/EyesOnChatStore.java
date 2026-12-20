package org.eyeson.inputbridge;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;

/** Stores the completed transcript and copies of the exact evidence sent with each answer. */
final class EyesOnChatStore extends SQLiteOpenHelper {
    record Turn(long id, long replyTo, String question, String answer, String error,
            List<EyesOnEvidenceLabel> evidence) {}

    private static EyesOnChatStore instance;

    static synchronized EyesOnChatStore get(Context context) {
        if (instance == null) instance = new EyesOnChatStore(context.getApplicationContext());
        return instance;
    }

    private EyesOnChatStore(Context context) {
        super(context, "eyeson-chat.db", null, 1);
    }

    @Override public void onConfigure(SQLiteDatabase db) {
        db.setForeignKeyConstraintsEnabled(true);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("""
                CREATE TABLE turn (
                  id INTEGER PRIMARY KEY, reply_to INTEGER REFERENCES turn(id),
                  question TEXT NOT NULL, answer TEXT NOT NULL, error TEXT,
                  request_id TEXT, search_key TEXT)
                """);
        db.execSQL("""
                CREATE TABLE frame (
                  turn_id INTEGER NOT NULL REFERENCES turn(id) ON DELETE CASCADE,
                  position INTEGER NOT NULL, stream_id TEXT NOT NULL, frame_id INTEGER NOT NULL,
                  observed_ms INTEGER, jpeg BLOB NOT NULL, episode TEXT, episode_json TEXT,
                  confidence REAL NOT NULL, PRIMARY KEY(turn_id, position))
                """);
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        throw new IllegalStateException("Unsupported EyesOn chat database version " + oldVersion);
    }

    List<Turn> turns() {
        List<Turn> history = new ArrayList<>();
        try (Cursor rows = getReadableDatabase().rawQuery("""
                SELECT t.id, t.reply_to, t.question, t.answer, t.error,
                       f.stream_id, f.frame_id, f.episode, f.episode_json
                FROM turn t LEFT JOIN frame f ON f.turn_id = t.id
                ORDER BY t.id, f.position
                """, null)) {
            Turn current = null;
            while (rows.moveToNext()) {
                if (current == null || current.id() != rows.getLong(0)) {
                    current = new Turn(rows.getLong(0), rows.getLong(1), rows.getString(2),
                            rows.getString(3), rows.getString(4), new ArrayList<>(2));
                    history.add(current);
                }
                if (!rows.isNull(5)) {
                    current.evidence().add(EyesOnEvidenceLabel.from(rows.getString(5), rows.getLong(6),
                            rows.getString(7), rows.getString(8)));
                }
            }
        }
        return history;
    }

    long save(long replyTo, String question, String answer, String error, EyesOnQuery.Trace trace) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ContentValues turn = new ContentValues();
            if (replyTo > 0) turn.put("reply_to", replyTo);
            turn.put("question", question);
            turn.put("answer", answer);
            turn.put("error", error);
            if (trace != null) {
                turn.put("request_id", trace.requestId());
                turn.put("search_key", trace.searchKey());
            }
            long id = db.insertOrThrow("turn", null, turn);
            if (trace != null) {
                for (int index = 0; index < trace.frames().size(); index++) {
                    EyesOnQuery.Evidence evidence = trace.frames().get(index);
                    ContentValues frame = new ContentValues();
                    frame.put("turn_id", id);
                    frame.put("position", index);
                    frame.put("stream_id", evidence.streamId);
                    frame.put("frame_id", evidence.frameId);
                    if (evidence.knownTime) frame.put("observed_ms", evidence.time);
                    frame.put("jpeg", evidence.jpeg);
                    frame.put("episode", evidence.episode);
                    frame.put("episode_json", evidence.episodeMetadata);
                    frame.put("confidence", evidence.confidence);
                    db.insertOrThrow("frame", null, frame);
                }
            }
            db.setTransactionSuccessful();
            return id;
        } finally {
            db.endTransaction();
        }
    }

    EyesOnQuery.Trace trace(long turnId) {
        SQLiteDatabase db = getReadableDatabase();
        String[] id = {Long.toString(turnId)};
        String request;
        String key;
        try (Cursor turn = db.rawQuery("SELECT request_id, search_key FROM turn WHERE id = ?", id)) {
            if (!turn.moveToFirst() || turn.isNull(1)) return null;
            request = turn.getString(0);
            key = turn.getString(1);
        }
        List<EyesOnQuery.Evidence> frames = new ArrayList<>(2);
        try (Cursor rows = db.rawQuery("""
                SELECT stream_id, frame_id, observed_ms, jpeg, episode, episode_json, confidence
                FROM frame WHERE turn_id = ? ORDER BY position
                """, id)) {
            while (rows.moveToNext()) frames.add(new EyesOnQuery.Evidence(rows.getString(0), rows.getLong(1),
                    rows.getLong(2), !rows.isNull(2), rows.getBlob(3), rows.getString(4), rows.getString(5),
                    rows.getDouble(6)));
        }
        return new EyesOnQuery.Trace(request, key, List.copyOf(frames));
    }
}
