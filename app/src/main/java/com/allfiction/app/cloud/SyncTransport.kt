package com.allfiction.app.cloud

import java.io.File

/** 원격 파일 한 개 */
data class RemoteFile(val id: String, val name: String, val modifiedTime: String, val size: Long, val props: Map<String, String>)

/**
 * 폰 ↔ 웹앱 파일 교환 창고 추상화.
 * 지금은 Google 드라이브 구현([DriveStorage])이 있고, 다른 저장소(B2·같은 Wi-Fi 직접 전송 등)로
 * 바꿀 때는 이 인터페이스만 새로 구현하면 됩니다.
 *
 * 폴더 규칙: [INBOX] = 폰 → 웹앱 원재료 (처리 후 삭제), [OUTBOX] = 웹앱 → 폰 결과.
 */
interface SyncTransport {
    val name: String
    /** 로그인·설정이 끝나 바로 쓸 수 있는지 */
    val ready: Boolean
    suspend fun list(folderName: String): List<RemoteFile>
    /** @return 원격 파일 id */
    suspend fun upload(folderName: String, file: File, mime: String, props: Map<String, String> = emptyMap()): String
    suspend fun download(fileId: String, dest: File): File
    suspend fun downloadText(fileId: String): String
    /** 같은 이름이 있으면 내용을 바꾸고 없으면 만듭니다 (상태 파일용) */
    suspend fun put(folderName: String, name: String, bytes: ByteArray, mime: String)

    companion object {
        const val INBOX = "inbox"
        const val OUTBOX = "outbox"
    }
}
