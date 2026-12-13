package com.example.subtitleplayer
import android.content.*
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract as DC
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.shadows.ShadowContentResolver
import java.io.*
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
class LibraryRescanIoTest {
    private fun tag(title:String):ByteArray{
        fun frame(k:String,b:ByteArray)=k.toByteArray()+ByteBuffer.allocate(6).putInt(b.size).array()+b
        val frames=frame("TIT2",byteArrayOf(0)+title.toByteArray())+frame("TPE1",byteArrayOf(0)+"Test Artist".toByteArray())+frame("APIC",ByteArray(65536))
        val length=ByteArray(4){((frames.size shr (7*(3-it))) and 127).toByte()}
        return "ID3".toByteArray()+byteArrayOf(3,0,0)+length+frames
    }
    @Test fun countIO(){
        val ctx=RuntimeEnvironment.getApplication()
        val root=Uri.parse("content://scan.sample/tree/Music")
        var total=1164
        var changed=false
        val opens=java.util.concurrent.atomic.AtomicInteger()
        var queries=0
        val bytes=java.util.concurrent.atomic.AtomicLong()
        val shadow=Shadows.shadowOf(ctx.contentResolver)
        val standard=tag("Track title")
        val replacement=tag("Other title")
        val provider=object:ContentProvider(){
            override fun onCreate()=true
            override fun getType(uri:Uri):String?=null
            override fun insert(uri:Uri,values:ContentValues?):Uri?=null
            override fun delete(uri:Uri,s:String?,args:Array<out String>?)=0
            override fun update(uri:Uri,v:ContentValues?,s:String?,args:Array<out String>?)=0
            override fun query(uri:Uri,cols:Array<out String>?,s:String?,args:Array<out String>?,sort:String?):android.database.Cursor? {
                val parent=DC.getDocumentId(uri)
                queries++
                return MatrixCursor(cols!!).apply{
                    if(parent=="Music"){
                        for(i in 0..96)addRow(arrayOf<Any>("Music/F$i","F$i",DC.Document.MIME_TYPE_DIR,0L,1L))
                    }else{
                        val folder=parent.substringAfterLast("F").toInt()
                        for(i in folder until total step 97){
                            val id="$parent/Track$i.mp3"
                            val modified=changed && i==0
                            addRow(arrayOf<Any>(id,"Track$i.mp3","audio/mpeg",9000000L,if(modified) 2L else 1L))
                            shadow.registerInputStreamSupplier(DC.buildDocumentUriUsingTree(root,id)){
                                opens.incrementAndGet()
                                object:ByteArrayInputStream(if(modified)replacement else standard){
                                    override fun read(b:ByteArray,off:Int,len:Int):Int{
                                        val n=super.read(b,off,len)
                                        if(n>0)bytes.addAndGet(n.toLong())
                                        return n
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        provider.attachInfo(ctx,android.content.pm.ProviderInfo().apply{authority="scan.sample"})
        ShadowContentResolver.registerProviderInternal("scan.sample",provider)
        var previewCount = 0
        fun compare(scenario:String, expected:Int){
            fun reset(){opens.set(0);queries=0;bytes.set(0)}
            fun report(mode:String,lib:MusicLibrary){
                println("$scenario $mode songs=${lib.allSongs.size} queries=$queries opens=$opens bytes=$bytes")
                assertEquals(total,lib.allSongs.size)
                assertEquals(98,queries)
                assertTrue(lib.allSongs.all { it.artist=="Test Artist" })
            }
            reset()
            val scanner=LibraryScanner(ctx,ctx.contentResolver)
            scanner.forceRebuild=scenario=="force"
            scanner.onPreview={ list ->
                previewCount++
                assertEquals(total,list.allSongs.size)
            }
            val actual=scanner.scanAll(listOf(root))
            report("production",actual)
            assertEquals(expected,opens.get())
            assertTrue(bytes.get() <= 80L*expected)
            assertEquals(if(scenario=="filename" || scenario=="force") "Track0" else if(changed) "Other title" else "Track title",
                actual.allSongs.first{it.fileStem=="Track0"}.title)
        }
        compare("first",1164)
        compare("repeat",0)
        total+=10
        compare("add10",10)
        changed=true
        compare("edit1",1)
        total-=1
        compare("remove1",0)
        ctx.getSharedPreferences("player",0).edit().putBoolean("title_from_filename",true).commit()
        compare("filename",0)
        compare("force",1173)
        assertEquals(4,previewCount)
        LibraryCache.loadTags(ctx)
    }
}
