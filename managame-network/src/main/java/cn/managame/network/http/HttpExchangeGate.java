package cn.managame.network.http;

import cn.managame.metrics.Counter;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpStatusClass;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.LastHttpContent;

/**
 * Keeps responses in request order, which HTTP/1.1 requires even when requests are answered asynchronously or
 * pipelined: once a request has been read completely, reading stops, and the FlowControlHandler before this one
 * holds any further input until the final response to that request has been written. Interim 1xx responses,
 * such as 100 Continue, do not end an exchange.
 */
final class HttpExchangeGate extends ChannelDuplexHandler {
    private final Counter[] responses;
    private boolean resumeAfterLastContent;

    HttpExchangeGate(Counter[] responses) { this.responses = responses; }

    @Override public void channelRead(ChannelHandlerContext ctx, Object message) {
        if (message instanceof LastHttpContent) ctx.channel().config().setAutoRead(false);
        ctx.fireChannelRead(message);
    }

    @Override public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) {
        if (message instanceof HttpResponse response) {
            int index = response.status().code() / 100 - 2;
            if (index >= 0 && index < responses.length) responses[index].increment();
            // HttpServerKeepAliveHandler has already applied the request's close decision to the response.
            resumeAfterLastContent = response.status().codeClass() != HttpStatusClass.INFORMATIONAL && HttpUtil.isKeepAlive(response);
        }
        if (resumeAfterLastContent && message instanceof LastHttpContent) {
            resumeAfterLastContent = false;
            promise = promise.unvoid();
            promise.addListener(written -> {
                if (written.isSuccess() && ctx.channel().isActive()) ctx.channel().config().setAutoRead(true);
            });
        }
        ctx.write(message, promise);
    }
}
