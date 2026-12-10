package com.crstlnz

import com.lagradost.cloudstream3.MainPageRequest
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class KuronimeTest {
    @Test
    fun testProvider() {
        runBlocking {
        val api = KuronimeProvider()
        val w = api.mainPage.first()
//        val mainPage = api.getMainPage(1, MainPageRequest(w.name, w.data, false))
        val data = api.search("Sono bisque")
//    println(data)
//
        print("Searched ${data?.first()?.url}")
        val detail = api.load(data?.first()?.url ?: "")

//        val detail = api.load(mainPage.items.first().list.first().url ?: "")

        println("Loading episodes for ${detail.episodes.values.first().first().data}")
        api.loadLinks(detail.episodes.values.first().first().data, false, { data ->
            println(data)
        }, { d -> println(d) })
      }
    }
}
