package com.gyk.webforge.service;

import reactor.core.publisher.Flux;

/** 生成输出属于可过期的预览，最终回复由聊天事务保存。 */
public interface VueTaskEventService {
    void append(long taskId, String text);
    Flux<Event> subscribe(long taskId, long lastSequence);
    void finish(long taskId);

    record Event(String type, long sequence, String text, boolean truncated) {}
}
