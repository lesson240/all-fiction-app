package com.allfiction.app.voice

import com.allfiction.app.creative.EmotionTone

/** 보이스 확인 예문 5개 (웹앱 보이스 탭의 예문과 같아요). 쇼츠 대사의 도입·긴장·흥분·질문·마무리 결을 골고루 들어 봐요. */
object VoiceSamples {
    data class Line(val tag: String, val text: String, val emotion: EmotionTone)

    val lines = listOf(
        Line("도입", "네온 아래, 오늘 밤 이 도시의 주인이 바뀐다.", EmotionTone.COLD),
        Line("긴장", "숨 죽여. 저 모퉁이 너머에 셋이 기다리고 있어.", EmotionTone.TENSE),
        Line("흥분", "지금이야! 한 번에 셋을 쓸어버렸어!", EmotionTone.TRIUMPHANT),
        Line("질문", "이게 정말 우연이라고 생각해?", EmotionTone.MOCKING),
        Line("마무리", "기억해. 마지막에 서 있는 건 언제나 나야.", EmotionTone.COLD),
    )
}
