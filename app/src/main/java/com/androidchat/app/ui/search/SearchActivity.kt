package com.androidchat.app.ui.search

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.Spannable
import android.text.SpannableString
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.androidchat.app.R
import com.androidchat.app.data.local.AppDatabase
import com.androidchat.app.data.local.entities.ConversationEntity
import com.androidchat.app.data.local.entities.MessageEntity
import com.androidchat.app.data.repository.ChatRepository
import com.androidchat.app.databinding.ActivitySearchBinding
import com.androidchat.app.databinding.ItemSearchResultBinding
import com.androidchat.app.ui.chat.ChatActivity
import com.androidchat.app.utils.toFormattedTime
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Searches every message stored on this device.
 *
 * Runs entirely against the local Room database — no Firestore reads — so searching is
 * instant and costs nothing against the free-tier quota.
 */
class SearchActivity : AppCompatActivity() {

    companion object {
        /** Optional: restrict the search to a single conversation. */
        const val EXTRA_CONVERSATION_ID = "conversation_id"
    }

    private lateinit var binding: ActivitySearchBinding
    private val repo by lazy { ChatRepository(applicationContext) }
    private lateinit var adapter: ResultsAdapter
    private var searchJob: Job? = null
    private var scopedConversationId: String? = null
    /** conversationId → display name, so each result can show which chat it came from. */
    private var chatNames: Map<String, String> = emptyMap()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySearchBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        scopedConversationId = intent.getStringExtra(EXTRA_CONVERSATION_ID)

        adapter = ResultsAdapter()
        binding.rvResults.adapter = adapter

        lifecycleScope.launch {
            chatNames = AppDatabase.getInstance(applicationContext)
                .conversationDao().getAllConversationsList()
                .associate { it.id to it.participantName }
            if (scopedConversationId != null) {
                supportActionBar?.title = "Search in ${chatNames[scopedConversationId] ?: "chat"}"
            }
        }

        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) = runSearch(s.toString())
            override fun afterTextChanged(s: Editable?) {}
        })
    }

    private fun runSearch(query: String) {
        // Debounced so each keystroke doesn't fire its own DB query.
        searchJob?.cancel()
        if (query.isBlank()) {
            adapter.submit(emptyList())
            binding.tvEmpty.text = "Type to search your messages"
            binding.tvEmpty.visibility = View.VISIBLE
            return
        }
        searchJob = lifecycleScope.launch {
            delay(180)
            val results = repo.searchMessages(query).let { all ->
                scopedConversationId?.let { id -> all.filter { it.conversationId == id } } ?: all
            }
            adapter.query = query
            adapter.submit(results)
            binding.tvEmpty.text = "No messages found"
            binding.tvEmpty.visibility = if (results.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    private inner class ResultsAdapter : RecyclerView.Adapter<ResultsAdapter.VH>() {

        private var items: List<MessageEntity> = emptyList()
        var query: String = ""

        fun submit(list: List<MessageEntity>) {
            items = list
            notifyDataSetChanged()
        }

        inner class VH(val b: ItemSearchResultBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(ItemSearchResultBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val msg = items[position]
            holder.b.tvChatName.text = chatNames[msg.conversationId] ?: "Chat"
            holder.b.tvTime.text = msg.timestamp.toFormattedTime()
            holder.b.tvSnippet.text = highlight(msg.text ?: "", query)
            holder.b.root.setOnClickListener { openChat(msg) }
        }

        /** Highlights the matched term so the hit is obvious at a glance. */
        private fun highlight(text: String, term: String): CharSequence {
            val start = text.indexOf(term, ignoreCase = true)
            if (term.isEmpty() || start < 0) return text
            return SpannableString(text).apply {
                setSpan(
                    BackgroundColorSpan(ContextCompat.getColor(this@SearchActivity, R.color.bubble_sent)),
                    start, start + term.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
    }

    private fun openChat(msg: MessageEntity) {
        lifecycleScope.launch {
            val conv: ConversationEntity = repo.getConversation(msg.conversationId) ?: return@launch
            startActivity(Intent(this@SearchActivity, ChatActivity::class.java).apply {
                putExtra(ChatActivity.EXTRA_CONVERSATION_ID, conv.id)
                putExtra(
                    ChatActivity.EXTRA_PARTICIPANT_ID,
                    if (conv.isGroup) conv.groupId ?: conv.participantId else conv.participantId
                )
                putExtra(ChatActivity.EXTRA_PARTICIPANT_NAME, conv.participantName)
                putExtra(ChatActivity.EXTRA_IS_GROUP, conv.isGroup)
                putExtra(ChatActivity.EXTRA_GROUP_ID, conv.groupId)
                putExtra(ChatActivity.EXTRA_IS_LEFT_GROUP, conv.isLeftGroup)
            })
        }
    }
}
