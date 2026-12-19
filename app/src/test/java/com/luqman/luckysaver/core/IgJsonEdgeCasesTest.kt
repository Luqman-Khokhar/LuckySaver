package com.luqman.luckysaver.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IgJsonEdgeCasesTest {

    private fun photo(vararg sizes: Pair<String, Int>): JSONObject {
        val candidates = sizes.joinToString(",") { (url, w) -> """{"url":"$url","width":$w,"height":$w}""" }
        return JSONObject("""{"pk":"7","code":"c","media_type":1,"user":{"username":"u"},"image_versions2":{"candidates":[$candidates]}}""")
    }

    @Test fun bestPicksLargestCandidate() {
        val item = IgJson.parseMedia(photo("s" to 320, "m" to 750, "L" to 1440)).single()
        assertEquals("L", item.url)
    }

    @Test fun smallerPicksSmallestAboveTheFloor() {
        // 320 is a thumbnail (below the 640 floor), so 750 wins over both it and 1440.
        val item = IgJson.parseMedia(photo("s" to 320, "m" to 750, "L" to 1440), preferSmaller = true).single()
        assertEquals("m", item.url)
    }

    @Test fun smallerFallsBackToLargestWhenEverythingIsBelowTheFloor() {
        val item = IgJson.parseMedia(photo("a" to 200, "b" to 400), preferSmaller = true).single()
        assertEquals("b", item.url)
    }

    @Test fun candidatesWithoutUrlAreIgnored() {
        val node = JSONObject("""{"pk":"7","media_type":1,"image_versions2":{"candidates":[{"url":"","width":2000,"height":2000},{"url":"ok","width":100,"height":100}]}}""")
        assertEquals("ok", IgJson.parseMedia(node).single().url)
    }

    @Test fun nodeWithNoMediaYieldsNothing() {
        assertTrue(IgJson.parseMedia(JSONObject("""{"pk":"7","media_type":1}""")).isEmpty())
    }

    @Test fun missingOwnerFallsBackToInstagram() {
        val node = JSONObject("""{"pk":"7","media_type":1,"image_versions2":{"candidates":[{"url":"i","width":1,"height":1}]}}""")
        assertEquals("instagram", IgJson.parseMedia(node).single().owner)
    }

    @Test fun reelsMediaArrayShapeIsAccepted() {
        val json = JSONObject("""{"reels_media":[{"user":{"username":"z"},"items":[{"pk":"5","media_type":1,"image_versions2":{"candidates":[{"url":"i","width":1,"height":1}]}}]}]}""")
        val nodes = IgJson.parseReels(json)
        assertEquals(1, nodes.size)
        assertEquals("z", IgJson.parseMedia(nodes[0]).single().owner)
    }

    @Test fun emptyReelsResponseYieldsNothing() {
        assertTrue(IgJson.parseReels(JSONObject("""{"reels":{},"status":"ok"}""")).isEmpty())
    }

    @Test fun graphQlSidecarKeepsOrderAndKinds() {
        val node = JSONObject(
            """{"id":"99","shortcode":"abc","taken_at_timestamp":5,"owner":{"username":"o"},
              "edge_sidecar_to_children":{"edges":[
                {"node":{"is_video":false,"display_url":"img","dimensions":{"width":10,"height":20}}},
                {"node":{"is_video":true,"video_url":"vid","display_url":"thumb"}}]}}"""
        )
        val items = IgJson.parseGraphQl(node, "fallback")
        assertEquals(listOf("99_0", "99_1"), items.map { it.key })
        assertEquals(listOf(MediaKind.IMAGE, MediaKind.VIDEO), items.map { it.kind })
        assertEquals("thumb", items[1].thumbnailUrl)
        assertEquals("abc", items[0].shortcode)
    }

    @Test fun graphQlVideoFlagWithoutUrlFallsBackToImage() {
        val node = JSONObject("""{"id":"1","owner":{"username":"o"},"is_video":true,"display_url":"img"}""")
        val item = IgJson.parseGraphQl(node, "c").single()
        assertEquals(MediaKind.IMAGE, item.kind)
        assertEquals("img", item.url)
    }

    @Test fun fileNameTemplateTokensAndSanitising() {
        val item = IgJson.parseMedia(photo("a" to 1000)).single().copy(owner = "some.user", takenAt = 0)
        assertEquals("some.user_c_0.jpg", item.fileName())
        assertEquals("some.user-c.jpg", item.fileName("{user}-{code}"))
        // Anything outside [A-Za-z0-9._-] becomes an underscore, so a template can't smuggle in a path.
        assertEquals("a_b_0.jpg", item.fileName("a/b {index}"))
    }
}
