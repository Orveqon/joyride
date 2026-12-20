package inc.`fun`.joyride.skydive

import org.junit.Assert.assertTrue
import org.junit.Test

class AppMatcherTest {
    @Test fun matchesKoreanAndEnglishCalculatorNames() {
        val pkg = "com.sec.android.app.popupcalculator"
        assertTrue(AppMatcher.score(pkg, "계산기", "계산기") >= 100)
        assertTrue(AppMatcher.score(pkg, "계산기", "계산기 앱") >= 100)
        assertTrue(AppMatcher.score(pkg, "계산기", "Calculator") >= 60)
        assertTrue(AppMatcher.score(pkg, "계산기", "Calculator app") >= 60)
    }

    @Test fun matchesNormalizedPackagesAndKoreanLabels() {
        assertTrue(AppMatcher.score("com.kakao.talk", "카카오톡", "KakaoTalk") >= 60)
        assertTrue(AppMatcher.score("com.kakao.talk", "카카오톡", "카카오톡") >= 100)
        assertTrue(AppMatcher.score("com.nhn.android.nmap", "네이버지도", "네이버") >= 85)
        assertTrue(AppMatcher.score("com.google.android.youtube", "YouTube", "youtube") >= 100)
    }

    @Test fun matchesClockAndSettings() {
        assertTrue(AppMatcher.score("com.sec.android.app.clockpackage", "시계", "Clock") >= 60)
        assertTrue(AppMatcher.score("com.android.settings", "설정", "Settings") >= 60)
        assertTrue(AppMatcher.score("com.sec.android.app.camera", "카메라", "camera") >= 60)
    }
}
