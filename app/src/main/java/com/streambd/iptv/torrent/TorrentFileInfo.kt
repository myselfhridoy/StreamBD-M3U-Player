package com.streambd.iptv.torrent

/** মাল্টি-ফাইল টরেন্টে বাছাইয়ের তালিকার একটি সারি। [key] টরেন্টের ফাইল ইন্ডেক্স। */
data class TorrentFileInfo(val key: Int, val name: String, val size: Long)

/** ইউজার ফাইল বাছাই বাতিল করেছে। */
class TorrentCancelled : Exception("cancelled")
