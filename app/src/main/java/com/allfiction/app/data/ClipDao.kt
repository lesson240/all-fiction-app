package com.allfiction.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
abstract class ClipDao {

    // ───────── 조회 ─────────

    @Query("SELECT * FROM clips ORDER BY createdAt DESC LIMIT :limit")
    abstract fun observeRecent(limit: Int): Flow<List<ClipEntity>>

    @Query("SELECT state AS state, COUNT(*) AS count FROM clips GROUP BY state")
    abstract fun observeStateCounts(): Flow<List<StateCount>>

    @Query("SELECT state AS state, COUNT(*) AS count FROM clips GROUP BY state")
    abstract suspend fun stateCounts(): List<StateCount>

    @Query("SELECT * FROM clips WHERE id = :id")
    abstract suspend fun get(id: Long): ClipEntity?

    @Query("SELECT * FROM clips WHERE matchId = :matchId ORDER BY timestampMs")
    abstract suspend fun byMatch(matchId: String): List<ClipEntity>

    @Query("SELECT * FROM clips WHERE state = :state ORDER BY intensityScore DESC, createdAt ASC")
    abstract suspend fun byState(state: ClipState): List<ClipEntity>

    /** 렌더 대기 중 가장 오래된 1개 */
    @Query("SELECT * FROM clips WHERE state = 'PENDING' ORDER BY createdAt ASC LIMIT 1")
    abstract suspend fun nextPending(): ClipEntity?

    /** 업로드할 차례인 클립: 새로 렌더된 것 + 대기 시간이 지난 재시도 큐 */
    @Query(
        """
        SELECT * FROM clips
        WHERE isTestRender = 0
          AND (state = 'RENDERED' OR (state = 'RETRY_QUEUE' AND notBeforeMs <= :now))
        ORDER BY intensityScore DESC, createdAt ASC
        """
    )
    abstract suspend fun uploadable(now: Long): List<ClipEntity>

    /** 오늘(:dayStartMs 이후) 업로드한 개수 → 일일 상한 확인 */
    @Query("SELECT COUNT(*) FROM clips WHERE state = 'UPLOADED' AND uploadedAt >= :dayStartMs")
    abstract suspend fun uploadedSince(dayStartMs: Long): Int

    /** 48시간이 지났지만 아직 성과를 못 잰 업로드 */
    @Query(
        """
        SELECT * FROM clips
        WHERE state = 'UPLOADED' AND youtubeVideoId IS NOT NULL
          AND views48h IS NULL AND uploadedAt <= :cutoffMs
        """
    )
    abstract suspend fun awaitingMetrics(cutoffMs: Long): List<ClipEntity>

    @Query("SELECT AVG(views48h) FROM clips WHERE views48h IS NOT NULL")
    abstract suspend fun averageViews48h(): Double?

    @Query("SELECT COUNT(*) FROM clips WHERE state = 'UPLOADED' AND isTestRender = 0")
    abstract suspend fun uploadedCount(): Int

    // ───────── 쓰기 ─────────

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insert(clip: ClipEntity): Long

    @Update
    abstract suspend fun update(clip: ClipEntity)

    /**
     * 조건부 상태 전환. 현재 상태가 [from] 일 때만 바꿉니다.
     * @return 바뀐 행 수 (0 이면 다른 작업이 먼저 상태를 바꾼 것)
     */
    @Query(
        """
        UPDATE clips SET state = :to, updatedAt = :now
        WHERE id = :id AND state = :from
        """
    )
    abstract suspend fun compareAndSetState(id: Long, from: ClipState, to: ClipState, now: Long): Int

    @Query("UPDATE clips SET intensityScore = MAX(intensityScore, :score), mergedPeakCount = mergedPeakCount + 1, updatedAt = :now WHERE id = :id")
    abstract suspend fun mergePeak(id: Long, score: Float, now: Long): Int

    // ───────── 복구 · 정리 ─────────

    /**
     * 앱 강제 종료·재부팅으로 IN_PROGRESS 에 멈춘 작업을 PENDING 으로 되돌립니다.
     * 앱 시작 시(Application.onCreate)와 렌더 워커 시작 시 호출합니다.
     * @return 복구한 개수
     */
    @Query("UPDATE clips SET state = 'PENDING', attempts = attempts + 1, updatedAt = :now WHERE state = 'IN_PROGRESS'")
    abstract suspend fun recoverInProgress(now: Long): Int

    /** 0.3.0 에서 '업로드 대기'로 남은 테스트 클립을 테스트 완료 상태로 옮깁니다. */
    @Query("UPDATE clips SET state = 'TEST_DONE' WHERE state = 'RENDERED' AND isTestRender = 1")
    abstract suspend fun fixLegacyTestClips(): Int

    /** 캡처 서비스가 판 종료 처리 전에 죽은 경우: 오래된 CAPTURED 묶음을 찾아 다시 선별합니다. */
    @Query("SELECT DISTINCT matchId FROM clips WHERE state = 'CAPTURED' AND createdAt <= :olderThanMs")
    abstract suspend fun orphanCapturedMatches(olderThanMs: Long): List<String>

    /** 72시간 지난 FAILED, 선별 탈락 항목 (파일 삭제 후 행 삭제용) */
    @Query("SELECT * FROM clips WHERE (state = 'FAILED' OR state = 'DISCARDED') AND updatedAt <= :cutoffMs")
    abstract suspend fun expired(cutoffMs: Long): List<ClipEntity>

    /** 같은 원본을 쓰는 행 수 (다시 만들기 행은 원본을 공유) */
    @Query("SELECT COUNT(*) FROM clips WHERE rawPath = :path")
    abstract suspend fun countRaw(path: String): Int

    @Query("DELETE FROM clips WHERE id IN (:ids)")
    abstract suspend fun deleteByIds(ids: List<Long>): Int

    /** 판 종료 시 상위 N개 선별: 나머지는 DISCARDED */
    @Transaction
    open suspend fun selectTopForMatch(matchId: String, keep: Int): SelectionResult {
        val captured = byMatch(matchId).filter { it.state == ClipState.CAPTURED }
        val ranked = captured.sortedWith(
            compareByDescending<ClipEntity> { it.intensityScore }.thenBy { it.timestampMs }
        )
        val kept = ranked.take(keep.coerceAtLeast(0))
        val dropped = ranked.drop(keep.coerceAtLeast(0))
        kept.forEach { compareAndSetState(it.id, ClipState.CAPTURED, ClipState.PENDING, System.currentTimeMillis()) }
        dropped.forEach { compareAndSetState(it.id, ClipState.CAPTURED, ClipState.DISCARDED, System.currentTimeMillis()) }
        return SelectionResult(kept, dropped)
    }
}

data class StateCount(val state: ClipState, val count: Int)

data class SelectionResult(val kept: List<ClipEntity>, val dropped: List<ClipEntity>)
