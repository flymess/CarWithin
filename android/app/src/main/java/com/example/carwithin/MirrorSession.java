package com.example.carwithin;

import android.graphics.*;
import android.media.*;
import android.os.*;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.util.*;
import java.util.concurrent.locks.LockSupport;

public final class MirrorSession {
    public interface Listener {void log(String message);void stats(String message);void finished();}
    public interface FrameSource {
        boolean draw(Canvas canvas, Paint paint, int frame);
        default long freshFrames() { return -1; }
        default long captureStartedNs() { return 0; }
        default long readyNs() { return 0; }
        default boolean freshFrame() { return true; }
        default boolean hasFreshFrame() { return true; }
        default void submitted() {}
        default long maxReadyGapNs() { return 0; }
        default void close() {}
        /** Size of the picture the source draws, 0 when unknown. */
        default int sourceWidth() { return 0; }
        default int sourceHeight() { return 0; }
        /**
         * The real encoder canvas and scale mode, handed over once the dashboard has been
         * negotiated. The source must draw against these numbers, not against a profile
         * placeholder, otherwise the picture ends up cropped or letterboxed.
         *
         * <p>The crop rectangle is in source pixels; pass 0 for the right/bottom edge to
         * draw the whole picture.
         */
        default void setOutputGeometry(int canvasWidth,int canvasHeight,StreamProfile.Scale scale,int cropLeft,int cropTop,int cropRight,int cropBottom) {}
    }
    private final android.content.Context context;
    private final P2pController.Route route; // nullable for PXC hotspot mode
    private final Listener listener;
    private final File capture;
    private final boolean repeatKey;
    private final StreamProfile profile;
    private final FrameSource source;
    private volatile boolean stopped;
    private volatile DatagramSocket video,control;
    private volatile TailingConnection tailing;
    private volatile PxcServer pxcServer;

    public MirrorSession(android.content.Context context,P2pController.Route route,File capture,boolean repeatKey,StreamProfile profile,FrameSource source,Listener listener) {
        this.context=context.getApplicationContext();this.route=route;this.capture=capture;this.repeatKey=repeatKey;this.profile=profile;this.listener=listener;
        this.source=source!=null?source:(canvas,paint,frame)->{
            canvas.save();canvas.scale(canvas.getWidth()/848f,canvas.getHeight()/480f);TestPattern.draw(canvas,paint,frame,profile.fps());canvas.restore();return true;
        };
    }
    public void stop() {
        stopped=true;
        PxcServer pxc=pxcServer;
        if(pxc!=null) pxc.stop();
        TailingConnection connection=tailing;
        if(connection!=null) {
            if(profile.transport()==StreamProfile.Transport.ZEEHO_TCP)connection.cancelVideoRead();
            else connection.close();
        }

    }
    private DatagramSocket socket(int port) throws Exception {
        if(route==null) throw new IllegalStateException("P2P route required");
        DatagramSocket s=new DatagramSocket(null);
        try {
            if(route.network()!=null)route.network().bindSocket(s);
            s.bind(new InetSocketAddress(route.local(),port));
            s.connect(route.remote(),port);s.setSoTimeout(1);s.setSendBufferSize(256*1024);
            return s;
        } catch(Exception e){s.close();throw e;}
    }
    public void run() {
        if (stopped) return;
        if(profile.transport()==StreamProfile.Transport.TAILING_TCP && route!=null){runTailing();return;}
        if(profile.codec()==StreamProfile.Codec.JPEG){runJpeg();return;}
        boolean zeeho=profile.transport()==StreamProfile.Transport.ZEEHO_TCP && route!=null;
        boolean pxcMode=profile.transport()==StreamProfile.Transport.PXC;
        TailingConnection zeehoConn=zeeho?new TailingConnection(context,route,profile,listener):null;
        tailing=zeehoConn;
        PxcServer pxc=pxcMode?new PxcServer(context, VogeDiagLogger.get(context), null, msg -> { listener.log(msg); return kotlin.Unit.INSTANCE; }):null;
        pxcServer=pxc;
        MediaCodec codec=null;GpuEncoderSurface gpu=null;Bitmap bitmap=null;FileOutputStream saved=null;
        long[] packets={0},bytes={0};int frames=0,replies=0,counter=0;long lastReply=0;
        // v14: the geometry the dashboard negotiated, read live and never taken from a
        // cache that only the wait loop could fill.
        int negotiatedWidth=0,negotiatedHeight=0,negotiatedFps=0;
        int[] pxcCanvas=null;
        try {
            if(stopped)return;
            boolean self=route==null && !pxcMode;
            if(zeehoConn!=null)zeehoConn.start();
            else if(pxc!=null) {
                String localIp = VogeNetwork.localIpv4(context);
                if(localIp==null || localIp.isEmpty()) localIp = route!=null && route.local()!=null ? route.local().getHostAddress() : "0.0.0.0";
                listener.log("PXC：本机 IP="+localIp+"，启动监听/探测（端口占用会自动重试）");
                VogeDiagLogger.get(context).log("INFO","PXC_STARTUP","MirrorSession starting PXC localIp="+localIp+" manualIp="+(pxc==null?"":"from server"));
                pxc.startAndRemember(localIp);
                // v11: a missing dashboard is a waiting state, not the end of the session.
                // This loop keeps the MirrorSession (and therefore the CarLife source and
                // preview) alive while the PXC worker retries in the background. Only a
                // real link failure or the user's stop leaves the loop.
                listener.log("PXC：等待仪表，后台自动重连；CarLife 预览保持");
                listener.stats("等待仪表…（确认热点与仪表投屏页，后台自动重连）");
                int shownRetries=pxc.waitRetries();
                while(!stopped && !pxc.isMediaReady()) {
                    // v14: the size is synced here as well, so the handshake path and the
                    // "already connected" path end up with the same geometry.
                    if(pxc.awaitMediaReady(1000)){pxc.refreshNegotiated();break;}
                    if(stopped)break;
                    pxc.checkHealth(); // a real link failure still ends the session; absence does not
                    if(!pxc.isMediaReady())LockSupport.parkNanos(100_000_000L);
                    int retries=pxc.waitRetries();
                    if(retries!=shownRetries) {
                        shownRetries=retries;
                        listener.stats("等待仪表…已重试 "+retries+" 次（确认热点与仪表投屏页）");
                    }
                }
                if(stopped)return;
                if(!pxc.isMediaReady()) {
                    pxc.checkHealth(); // surfaces the failure, if any
                    return;
                }
                // v14: unconditional sync. The dashboard may have connected before the wait
                // loop ran, so the negotiated size must never depend on the loop body.
                pxc.refreshNegotiated();
                negotiatedWidth=pxc.negotiatedWidth();
                negotiatedHeight=pxc.negotiatedHeight();
                negotiatedFps=pxc.negotiatedFps();
                // v14: the encoder canvas never exceeds the negotiated size, so the picture
                // is never magnified onto pixels the bitrate cannot pay for.
                pxcCanvas=PxcCanvasPolicy.canvasFor(negotiatedWidth,negotiatedHeight);
                boolean canvasEqNegotiated=pxcCanvas[0]==negotiatedWidth&&pxcCanvas[1]==negotiatedHeight;
                listener.stats("仪表已连接，正在启动推流…");
                String readyLog=String.format(Locale.US,
                    "negotiated=%dx%d@%d canvas=%dx%d canvasEqNegotiated=%s target=%s",
                    negotiatedWidth,negotiatedHeight,negotiatedFps,pxcCanvas[0],pxcCanvas[1],canvasEqNegotiated,pxc.lastTarget());
                VogeDiagLogger.get(context).log("INFO","PXC_READY",readyLog);
                listener.log("PXC：媒体协商完成 "+negotiatedWidth+"x"+negotiatedHeight+"@"+negotiatedFps
                    +"（编码画布 "+pxcCanvas[0]+"x"+pxcCanvas[1]+"）target="+pxc.lastTarget());
                long srcFreshAtReady=source.freshFrames();
                boolean srcHasFresh=source.hasFreshFrame();
                String srcReady="media ready sourceFresh="+srcFreshAtReady+" hasFreshFrame="+srcHasFresh+" captureStartedNs="+source.captureStartedNs();
                listener.log("PXC：画面源检查 "+srcReady);
                VogeDiagLogger.get(context).log("INFO","PXC_SOURCE",srcReady);
            }
            else if(!self) {
                video=socket(5012);control=socket(5013);
                listener.log("UDP 已绑定 "+route.local().getHostAddress()+":5012/5013 → "+route.remote().getHostAddress()+
                    (route.network()==null?"（P2P 本地地址绑定）":"（P2P Network 绑定）"));
            }
            if(capture!=null)saved=new FileOutputStream(capture);
            int width=negotiatedWidth>0?negotiatedWidth:profile.width();
            int height=negotiatedHeight>0?negotiatedHeight:profile.height();
            int fps=negotiatedFps>0?negotiatedFps:profile.fps();
            int bitrate=profile.bitrate();
            StreamProfile.Scale scale=profile.scale();
            int[] crop=null;
            if(pxc!=null&&pxcCanvas!=null) {
                // The encoder canvas is exactly the dashboard-negotiated size; nothing is
                // magnified, so the bitrate is spent on pixels the dashboard really shows.
                width=pxcCanvas[0];height=pxcCanvas[1];
                bitrate=PxcCanvasPolicy.bitrateFor(width,height,bitrate);
                boolean canvasEqNegotiated=width==negotiatedWidth&&height==negotiatedHeight;
                String canvasLog=String.format(Locale.US,
                    "PXC_CANVAS canvas=%dx%d negotiated=%dx%d canvasEqNegotiated=%s bitrate=%d basis=%s",
                    width,height,negotiatedWidth,negotiatedHeight,canvasEqNegotiated,bitrate,
                    PxcCanvasPolicy.bitrateBasis(width,height,bitrate));
                listener.log(canvasLog);
                try{VogeDiagLogger.get(context).log("INFO","PXC_CANVAS",canvasLog);}catch(Exception ignored){}
                if(!canvasEqNegotiated) {
                    String mismatch=String.format(Locale.US,
                        "PXC_SIZE_MISMATCH canvas=%dx%d negotiated=%dx%d note=canvas-rounded-to-even-dimension",
                        width,height,negotiatedWidth,negotiatedHeight);
                    listener.log(mismatch);
                    try{VogeDiagLogger.get(context).log("WARN","PXC_SIZE_MISMATCH",mismatch);}catch(Exception ignored){}
                }
            }
            if(pxc!=null) {
                // The dashboard-negotiated geometry wins over the profile placeholder.
                String enc=String.format(Locale.US,
                    "PXC_ENCODE profile=%dx%d@%d negotiated=%dx%d@%d using=%dx%d@%d bitrate=%d keyFrameRate=%d scale=%s",
                    profile.width(),profile.height(),profile.fps(),
                    negotiatedWidth,negotiatedHeight,pxc.negotiatedFps(),
                    width,height,fps,bitrate,fps,scale.name());
                listener.log("PXC：编码参数 "+width+"×"+height+"@"+fps+"（仪表协商值优先，profile 默认 "+profile.width()+"×"+profile.height()+"@"+profile.fps()+"）");
                try{VogeDiagLogger.get(context).log("INFO","PXC_ENCODE",enc);}catch(Exception ignored){}
            }
            // The wanted canvas first, then sizes every device supports, so a MediaCodec
            // that refuses the projection size does not kill the whole session.
            int[][] candidates=pxc!=null
                ?new int[][]{{width,height},{negotiatedWidth,negotiatedHeight},{800,480},{640,360}}
                :new int[][]{{width,height}};
            Exception lastFailure=null;String encoderName=null;boolean encoderReady=false;boolean encoderCbr=false;
            int wantedWidth=width,wantedHeight=height;
            for(int[] candidate:candidates) {
                int cw=candidate[0],ch=candidate[1];
                if(cw<64||ch<64||cw%2!=0||ch%2!=0||cw>1920||ch>1920||(long)cw*ch>2073600L)continue;
                try {
                    EncoderSetup setup=configureEncoder(cw,ch,bitrate,fps);
                    codec=setup.codec;gpu=setup.gpu;encoderName=setup.name;encoderCbr=setup.cbr;
                    width=cw;height=ch;encoderReady=true;
                    if(cw!=wantedWidth||ch!=wantedHeight) {
                        String applied=String.format(Locale.US,"PXC_ENCODER_FALLBACK applied=%dx%d wanted=%dx%d reason=编码器不接受首选画布",
                            cw,ch,wantedWidth,wantedHeight);
                        listener.log(applied);
                        try{VogeDiagLogger.get(context).log("WARN","PXC_ENCODER_FALLBACK",applied);}catch(Exception ignored){}
                    }
                    if(setup.gpu!=null)listener.log("输入路径：OpenGL → 编码器Surface（省去CPU RGB→YUV，来源仍为Bitmap）");
                    else listener.log("输入路径：CPU RGB→YUV（编码器无 Surface 输入）");
                    break;
                } catch(Exception e) {
                    lastFailure=e;
                    String fail=String.format(Locale.US,"PXC_ENCODER_FALLBACK tried=%dx%d reason=%s",
                        cw,ch,e.getClass().getSimpleName()+": "+e.getMessage());
                    listener.log(fail);
                    try{VogeDiagLogger.get(context).log("WARN","PXC_ENCODER_FALLBACK",fail);}catch(Exception ignored){}
                }
            }
            if(!encoderReady)throw new IllegalStateException("H.264 编码器初始化失败: "+(lastFailure==null?"未知":lastFailure.getMessage()));
            // v7: pin the bitrate after start and keep re-asserting it at runtime.
            applyEncoderBitrate(codec,bitrate);
            if(pxc!=null) {
                String bitrateLog=String.format(Locale.US,
                    "PXC_BITRATE requested=%d applied=%d mode=%s iFrameIntervalSec=1 refresh=runtime canvas=%dx%d@%d basis=%s",
                    bitrate,bitrate,encoderCbr?"CBR":"VBR",width,height,fps,
                    PxcCanvasPolicy.bitrateBasis(width,height,bitrate));
                listener.log(bitrateLog);
                try{VogeDiagLogger.get(context).log("INFO","PXC_BITRATE",bitrateLog);}catch(Exception ignored){}
            }
            // The source must draw against the real canvas, not against the profile placeholder.
            source.setOutputGeometry(width,height,scale,
                crop==null?0:crop[0],crop==null?0:crop[1],crop==null?0:crop[2],crop==null?0:crop[3]);
            if(Build.VERSION.SDK_INT>=29)listener.log("编码器能力：硬件加速="+codec.getCodecInfo().isHardwareAccelerated()+"，纯软件="+codec.getCodecInfo().isSoftwareOnly());
            listener.log("编码器 "+encoderName+"，"+width+"×"+height+" Baseline / "+fps+"fps / "+bitrate/1000+"kbps；约每0.5秒请求关键帧");
            bitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);
            Canvas canvas=new Canvas(bitmap);Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
            int[] rgb=gpu==null?new int[width*height]:null;
            byte[] yRow=gpu==null?new byte[width]:null;
            NinebotProtocol protocol=new NinebotProtocol();MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
            Kcp kcp=null;
            if(profile.transport()==StreamProfile.Transport.KCP && control!=null) {
                byte[] initial=NinebotProtocol.heartbeat(0);
                control.send(new DatagramPacket(initial,initial.length));
                byte[] reset=NinebotProtocol.bye();
                control.send(new DatagramPacket(reset,reset.length));
                long deadline=SystemClock.elapsedRealtime()+3000;
                Long conversation=null;
                while(!stopped && SystemClock.elapsedRealtime()<deadline) {
                    DatagramPacket response=new DatagramPacket(new byte[2048],2048);
                    try{control.receive(response);}catch(SocketTimeoutException e){continue;}
                    byte[] reply=Arrays.copyOf(response.getData(),response.getLength());
                    if(reply.length==24 && NinebotProtocol.heartbeatReply(reply)==0) {
                        conversation=NinebotProtocol.kcpConversation(reply);
                        break;
                    }
                }
                if(conversation==null)throw new IOException("七寸未完成KCP会话协商，请检查仪表投屏模式");
                kcp=new Kcp(conversation,(pkt,len)->{
                    if(stopped)throw new InterruptedIOException("已停止");
                    if(video!=null)video.send(new DatagramPacket(pkt,len));
                    packets[0]++;bytes[0]+=len;
                });
                kcp.setNodelay(1,10,2,true);
                kcp.setMtu(1400);kcp.setWndSize(10240,10240);
                listener.log("七寸KCP协商完成：conv="+conversation+"，MTU1400，窗口10240");
            }
            final Kcp kcpRef=kcp;
            byte[] csd=new byte[0];ByteArrayOutputStream partial=new ByteArrayOutputStream();
            long partialPts=-1;boolean partialKey=false;int submitted=0;
            long began=SystemClock.elapsedRealtime(),nextFrame=began,nextBeat=began+1000,nextSync=began+500,nextStats=began+1000,firstPts=-1,lastSubmittedAt=-1;
            Map<Integer,Long> probes=new LinkedHashMap<>();
            long lastStatsAt=began,lastSourceFrames=0,lastEncodedFrames=0,sourceFrames=0;
            record Pending(long captured,long ready,long drawStarted,long queued,boolean fresh) {}
            Map<Long,Pending> inFlight=new HashMap<>();
            long conversionNs=0,conversionCount=0,codecNs=0,codecCount=0;
            long sourceNs=0,busNs=0,phoneNs=0,phoneMaxNs=0,freshCount=0,sendNs=0,sendMaxNs=0,sendCount=0;
            long inputMaxNs=0,lastOutputNs=0,outputGapMaxNs=0;int keyCount=0,maxFrameBytes=0;
            // PXC frame pump state (goal B: keep encode free-running, satisfy dash requests).
            byte[] pxcLatestFrame=null;
            // Fresh-IDR gate: after media command 112 only a brand-new IDR may be served.
            boolean waitingFreshIdr=false;long freshIdrSince=0;int freshIdrDropped=0;
            // True between "new IDR stored" and "new IDR actually sent": a newer non-key
            // unit must not replace it, otherwise the first frame after 112 would not be an IDR.
            boolean pxcServeFreshOnly=false;
            // v8: the T-Box dashboard is the media-stream clock. Every aux 114 poll is
            // consumed and answered with the newest access unit; nothing is ever dropped.
            PxcPumpStats pxcPump=pxc!=null?new PxcPumpStats():null;
            if(pxcPump!=null) {
                String armed=String.format(Locale.US,
                    "PXC_PUMP fps=%d intervalMs=%d state=armed policy=answer-every-request droppedRequests=0",
                    fps,Math.max(1,Math.round(1000.0/fps)));
                listener.log(armed);
                try{VogeDiagLogger.get(context).log("INFO","PXC_PUMP",armed);}catch(Exception ignored){}
            }
            byte[] pxcLastSent=null;
            int[] lastPxcSource={-1,-1};
            while(!stopped && (!self || SystemClock.elapsedRealtime()-began<3000)) {
                long now=SystemClock.elapsedRealtime();
                // Media command 112: drop stale frames, ask the encoder for a sync frame and
                // serve nothing until that brand-new IDR (with SPS/PPS) shows up.
                if(pxc!=null && pxc.consumeFreshIdrResetRequest()) {
                    pxcLatestFrame=null;pxcLastSent=null;pxcServeFreshOnly=false;
                    waitingFreshIdr=true;freshIdrSince=now;freshIdrDropped=0;
                    Bundle sync=new Bundle();sync.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME,0);
                    try{codec.setParameters(sync);}catch(Exception ignored){}
                    nextSync=now+500;
                    String fresh=String.format(Locale.US,
                        "PXC_FRESH_IDR wait=true got=- bytes=0 hasSpsPps=false waitedMs=0 action=request-sync clearedLatest=true");
                    listener.log(fresh);
                    try{VogeDiagLogger.get(context).log("INFO","PXC_FRESH_IDR",fresh);}catch(Exception ignored){}
                }
                // v9: the encoder only runs on demand. A PXC submit needs a pending aux 114
                // poll (or the fresh-IDR gate) plus a fresh source picture; with no dashboard
                // connected nothing is submitted and the encoder stays completely idle.
                // Other transports keep the idle-slot pacing (no redundant UDP traffic).
                boolean pxcDemand=pxc!=null&&(waitingFreshIdr||pxc.hasPendingFrameRequest());
                boolean paceDue=pxc!=null
                    ?(pxcDemand&&now>=nextFrame&&(waitingFreshIdr||source.hasFreshFrame()))
                    :FramePacing.shouldSubmit(now,nextFrame,lastSubmittedAt,source.hasFreshFrame(),fps);
                if((kcpRef==null || kcpRef.waitSnd()<256) && inFlight.size()<2 && paceDue) {
                    if(now>=nextSync) {Bundle b=new Bundle();b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME,0);codec.setParameters(b);nextSync=now+500;}
                    long drawStartedNs=SystemClock.elapsedRealtimeNanos();
                    int input=source.draw(canvas,paint,submitted)?(gpu!=null?0:codec.dequeueInputBuffer(0)):-1;
                    if(pxc!=null) {
                        // The picture that really reaches the encoder, so a magnified (blurry)
                        // or letterboxed frame can be told apart from a sharp one.
                        int srcW=source.sourceWidth(),srcH=source.sourceHeight();
                        if(srcW>0&&srcH>0&&(srcW!=lastPxcSource[0]||srcH!=lastPxcSource[1])) {
                            lastPxcSource[0]=srcW;lastPxcSource[1]=srcH;
                            float[] rect=StreamProfile.rect(width,height,srcW,srcH,scale);
                            // v14: the real upscale, computed from the drawn rectangle.
                            boolean upscale=PxcCanvasPolicy.isUpscale(width,height,srcW,srcH,scale);
                            String src=String.format(Locale.US,
                                "PXC_ENCODE_SRC bitmap=%dx%d canvas=%dx%d negotiated=%dx%d scale=%s src=%dx%d rect=%.0f,%.0f,%.0f,%.0f upscale=%s upscaleOk=%s",
                                bitmap.getWidth(),bitmap.getHeight(),width,height,negotiatedWidth,negotiatedHeight,scale.name(),srcW,srcH,
                                rect[0],rect[1],rect[2],rect[3],upscale,!upscale);
                            listener.log(src);
                            try{VogeDiagLogger.get(context).log("INFO","PXC_ENCODE_SRC",src);}catch(Exception ignored){}
                        }
                    }
                    if(input>=0) {
                        long pts=(now-began)*1000;
                        if(gpu!=null)gpu.submit(bitmap,pts,source.freshFrame());
                        else {
                            bitmap.getPixels(rgb,0,width,0,0,width,height);
                            Image image=codec.getInputImage(input);
                            if(image==null)throw new IllegalStateException("编码器未提供 YUV 输入图像，需适配此手机输入格式");
                            try{writeYuv(image,rgb,width,height,yRow);}finally{image.close();}
                            codec.queueInputBuffer(input,0,width*height*3/2,pts,0);
                        }
                        long queuedNs=SystemClock.elapsedRealtimeNanos();
                        conversionNs+=queuedNs-drawStartedNs;conversionCount++;
                        inputMaxNs=Math.max(inputMaxNs,queuedNs-drawStartedNs);
                        long captured=source.captureStartedNs(),ready=source.readyNs();
                        inFlight.put(pts,new Pending(captured>0?captured:drawStartedNs,ready>0?ready:drawStartedNs,drawStartedNs,queuedNs,source.freshFrame()));submitted++;
                        source.submitted();lastSubmittedAt=now;
                        nextFrame=FramePacing.nextDeadline(now,nextFrame,fps);
                    }
                }
                // PXC requests are served by the pump below; while the fresh-IDR gate is
                // open nothing may go out at all (the poll flag simply stays coalesced).
                int output;
                while((output=codec.dequeueOutputBuffer(info,0))!=MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if(output==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat actual=codec.getOutputFormat();csd=new byte[0];
                        for(String k:new String[]{"csd-0","csd-1"})if(actual.containsKey(k))csd=Avc.join(csd,Avc.annexB(Avc.bytes(actual.getByteBuffer(k))));
                        listener.log("实际输出 "+actual);continue;
                    }
                    if(output<0)continue;
                    byte[] data;
                    try {
                        ByteBuffer b=codec.getOutputBuffer(output);
                        if(b==null||info.size==0)continue;
                        b.position(info.offset);b.limit(info.offset+info.size);data=Avc.bytes(b);
                    } finally {codec.releaseOutputBuffer(output,false);}
                    if((info.flags&MediaCodec.BUFFER_FLAG_CODEC_CONFIG)!=0){csd=Avc.annexB(data);continue;}
                    boolean key=(info.flags&MediaCodec.BUFFER_FLAG_KEY_FRAME)!=0;
                    if(partial.size()>0 && partialPts!=info.presentationTimeUs)throw new IllegalStateException("编码器分片 PTS 不一致");
                    partialPts=info.presentationTimeUs;partialKey|=key;partial.write(data,0,data.length);
                    if((info.flags&MediaCodec.BUFFER_FLAG_PARTIAL_FRAME)!=0)continue;
                    Pending pending=inFlight.remove(info.presentationTimeUs);
                    if(pending!=null){codecNs+=SystemClock.elapsedRealtimeNanos()-pending.queued();codecCount++;}
                    data=Avc.annexB(partial.toByteArray());partial.reset();key=partialKey||Avc.hasNal(data,5);partialKey=false;
                    if(key && (!Avc.hasNal(data,7)||!Avc.hasNal(data,8)))data=Avc.join(csd,data);
                    if(key && (!Avc.hasNal(data,7)||!Avc.hasNal(data,8)))throw new IllegalStateException("关键帧缺少 SPS/PPS");
                    if(firstPts<0)firstPts=info.presentationTimeUs;
                    long timestamp=Math.max(0,(info.presentationTimeUs-firstPts)/1000);
                    if(saved!=null)saved.write(data);
                    long sendStartedNs=SystemClock.elapsedRealtimeNanos();
                    if(pxc!=null) {
                        // Every access unit the encoder emits counts towards encodedFps,
                        // including the ones the fresh-IDR gate discards.
                        if(pxcPump!=null)pxcPump.onEncoded();
                        if(waitingFreshIdr && !key) {
                            // Fresh-IDR gate: a non-key access unit is neither served nor repeated.
                            freshIdrDropped++;
                        } else if(waitingFreshIdr) {
                            // First key frame after the gate opened. SPS/PPS were prepended above
                            // when the encoder did not repeat them, so this IDR is self-contained.
                            boolean hasSpsPps=Avc.hasNal(data,7)&&Avc.hasNal(data,8);
                            long waitedMs=SystemClock.elapsedRealtime()-freshIdrSince;
                            waitingFreshIdr=false;pxcServeFreshOnly=true;
                            String fresh=String.format(Locale.US,
                                "PXC_FRESH_IDR wait=false got=key bytes=%d hasSpsPps=%s waitedMs=%d dropped=%d",
                                data.length,hasSpsPps,waitedMs,freshIdrDropped);
                            listener.log(fresh);
                            try{VogeDiagLogger.get(context).log("INFO","PXC_FRESH_IDR",fresh);}catch(Exception ignored){}
                            pxcLatestFrame=data;
                        } else if(pxcServeFreshOnly) {
                            // The new IDR has not gone out yet; keep it as the one and only
                            // candidate so the first frame after 112 is still an IDR.
                            if(key)pxcLatestFrame=data;
                        } else {
                            // Only the newest encoded access unit is kept; there is no queue.
                            pxcLatestFrame=data;
                        }
                    } else if(zeehoConn!=null) {
                        zeehoConn.sendAvc(data);
                        packets[0]++;
                        bytes[0]+=data.length;
                    } else protocol.sendFrame(data,timestamp,key,repeatKey,p->{
                        if(stopped)throw new InterruptedIOException("已停止");
                        if(kcpRef!=null){kcpRef.send(p);kcpRef.update(SystemClock.elapsedRealtime());}
                        else{if(video!=null)video.send(new DatagramPacket(p,p.length));packets[0]++;bytes[0]+=p.length;}
                    });frames++;
                    long sentNs=SystemClock.elapsedRealtimeNanos(),sendElapsed=sentNs-sendStartedNs;
                    if(lastOutputNs>0)outputGapMaxNs=Math.max(outputGapMaxNs,sentNs-lastOutputNs);
                    lastOutputNs=sentNs;maxFrameBytes=Math.max(maxFrameBytes,data.length);if(key)keyCount++;
                    sendNs+=sendElapsed;sendMaxNs=Math.max(sendMaxNs,sendElapsed);sendCount++;
                    if(pending!=null && pending.fresh()) {
                        sourceNs+=Math.max(0,pending.ready()-pending.captured());
                        busNs+=Math.max(0,pending.drawStarted()-pending.ready());
                        long age=Math.max(0,sentNs-pending.captured());phoneNs+=age;phoneMaxNs=Math.max(phoneMaxNs,age);freshCount++;
                    }
                }
                // v9 frame pump: the T-Box is the clock - every aux 114 poll is consumed and
                // answered immediately. A newly encoded access unit goes out when one exists;
                // otherwise the previous unit is repeated without re-encoding. Nothing is ever
                // dropped, and the very first polls stay pending until a frame exists.
                if(pxc!=null && !waitingFreshIdr && (pxcLatestFrame!=null||pxcLastSent!=null) && pxc.awaitFrameRequest(0)) {
                    byte[] toSend=pxcLatestFrame!=null?pxcLatestFrame:pxcLastSent;
                    boolean repeated=toSend==pxcLastSent;
                    pxc.sendAvc(toSend);
                    pxcServeFreshOnly=false;
                    pxcLastSent=toSend;
                    pxcLatestFrame=null;
                    packets[0]++;bytes[0]+=toSend.length;
                    String pumpLine=pxcPump!=null?pxcPump.onServe(toSend.length,repeated,SystemClock.elapsedRealtime()):null;
                    if(pumpLine!=null) {
                        listener.log(pumpLine);
                        try{VogeDiagLogger.get(context).log("INFO","PXC_PUMP",pumpLine);}catch(Exception ignored){}
                    }
                }
                now=SystemClock.elapsedRealtime();
                long fresh=source.freshFrames();sourceFrames=Math.max(sourceFrames,fresh<0?submitted:fresh);
                if(kcpRef!=null && video!=null) {
                    for(int n=0;n<16;n++) {
                        DatagramPacket ack=new DatagramPacket(new byte[2048],2048);
                        try{video.receive(ack);}catch(SocketTimeoutException e){break;}
                        kcpRef.input(Arrays.copyOf(ack.getData(),ack.getLength()));
                    }
                    kcpRef.update(now);
                    if(kcpRef.getState()<0)throw new IOException("七寸KCP连接失效，请停止后重新连接仪表");
                }
                if(control!=null) {
                    if(now>=nextBeat) {
                        byte[] beat=NinebotProtocol.heartbeat(++counter);control.send(new DatagramPacket(beat,beat.length));
                        probes.put(counter,now);while(probes.size()>8)probes.remove(probes.keySet().iterator().next());nextBeat=now+1000;
                    }
                    for(int n=0;n<8;n++) {
                        DatagramPacket response=new DatagramPacket(new byte[2048],2048);
                        try{control.receive(response);}catch(SocketTimeoutException e){break;}
                        byte[] p=Arrays.copyOf(response.getData(),response.getLength());int c=NinebotProtocol.heartbeatReply(p);
                        Long sent=probes.remove(c);
                        if(sent!=null){replies++;lastReply=now;listener.log("RTCP #"+c+" 回应，往返 "+(SystemClock.elapsedRealtime()-sent)+"ms");}
                        else listener.log("RTCP RX "+p.length+"B "+NinebotProtocol.hex(p,48));
                    }
                }
                if(now>=nextStats) {
                    applyEncoderBitrate(codec,bitrate);
                    long elapsed=Math.max(1,now-lastStatsAt);
                    String rates=String.format(Locale.US,"来源 %.1f FPS · 编码 %.1f FPS",(sourceFrames-lastSourceFrames)*1000.0/elapsed,(frames-lastEncodedFrames)*1000.0/elapsed);
                    String transportLabel = (pxc!=null||zeeho)?"TCP":"RTP";
                    String transportStatus = self?"未发送网络数据":(pxc!=null||zeeho)?"仪表已请求/已发送 "+packets[0]+" 帧":"仪表 RTCP 回应 "+replies+" 次"+(lastReply==0?"；尚无回应":"；距上次 "+(now-lastReply)/1000+" 秒");
                    listener.stats((self?"本机自检":"发送中")+" · "+rates+"\n累计编码 "+frames+" 帧 · "+transportLabel+" "+packets[0]+" 包 / "+bytes[0]/1024+" KiB\n"+transportStatus);
                    listener.log("FPS："+rates+"，目标 "+fps+" FPS");
                    if(kcpRef!=null)listener.log("KCP待确认/排队："+kcpRef.waitSnd()+"段");
                    listener.log(String.format(Locale.US,"手机耗时：画面合成+输入准备 %.1f ms/帧，编码提交至输出 %.1f ms/帧，待编码 %d 帧（非端到端延迟）",
                        conversionNs/1e6/Math.max(1,conversionCount),codecNs/1e6/Math.max(1,codecCount),inFlight.size()));
                    if(freshCount>0)listener.log(String.format(Locale.US,"新来源帧：采集转换 %.1f ms，等候编码 %.1f ms，处理开始至发送返回 %.1f / 最大 %.1f ms（%d帧；不含仪表显示/空口排队）",
                        sourceNs/1e6/freshCount,busNs/1e6/freshCount,phoneNs/1e6/freshCount,phoneMaxNs/1e6,freshCount));
                    listener.log(String.format(Locale.US,"封包/发送：平均 %.1f / 最大 %.1f ms/帧",sendNs/1e6/Math.max(1,sendCount),sendMaxNs/1e6));
                    listener.log(String.format(Locale.US,"节奏：来源最大间隔 %.1f ms，输出最大间隔 %.1f ms，输入最长 %.1f ms，最大压缩帧 %.1f KiB，关键帧 %d（静止补帧间隔会变长）",
                        source.maxReadyGapNs()/1e6,outputGapMaxNs/1e6,inputMaxNs/1e6,maxFrameBytes/1024.0,keyCount));
                    inputMaxNs=0;outputGapMaxNs=0;keyCount=0;maxFrameBytes=0;
                    sourceNs=0;busNs=0;phoneNs=0;phoneMaxNs=0;freshCount=0;sendNs=0;sendMaxNs=0;sendCount=0;
                    conversionNs=0;conversionCount=0;codecNs=0;codecCount=0;
                    lastStatsAt=now;lastSourceFrames=sourceFrames;lastEncodedFrames=frames;
                    nextStats=now+1000;
                }
                LockSupport.parkNanos(1000000);
            }
            listener.log((self?"SELF_TEST_OK":"发送结束")+"：来源更新 "+sourceFrames+" 帧，编码 "+frames+" 帧，封包 "+packets[0]+" 个"+((pxc!=null||zeeho)?"（TCP）":"，RTCP 回应 "+replies+" 次")+
                (capture==null?"":"，本机视频="+capture.getName()));
        } catch(Exception e) {
            if(!stopped) {
                String msg = "会话失败：" + e.getClass().getSimpleName() + " / " + e.getMessage();
                listener.log(msg);
                try { VogeDiagLogger.get(context).log("ERROR","SESSION_FAIL", msg); } catch(Exception ignored) {}
            }
        }
        finally {
            try {
                if(pxc!=null){pxc.stop();pxcServer=null;}
                if(zeehoConn!=null){zeehoConn.finishMedia();zeehoConn.close();tailing=null;}
                if(control!=null) {try {byte[] b=NinebotProtocol.bye();control.send(new DatagramPacket(b,b.length));}catch(Exception ignored){} control.close();control=null;}
                if(video!=null){video.close();video=null;}
                if(codec!=null){try{codec.stop();}catch(Exception ignored){}codec.release();}
                if(gpu!=null)gpu.close();
                if(bitmap!=null)bitmap.recycle();if(saved!=null)try{saved.close();}catch(IOException ignored){}
                source.close();
            } finally {
                listener.finished();
            }
        }
    }
    /** One configured encoder together with the surface it renders into. */
    private static final class EncoderSetup {
        MediaCodec codec;GpuEncoderSurface gpu;String name;boolean cbr;
    }

    /** CBR is only requested when the encoder advertises it, so a strict device never fails to configure. */
    private static boolean supportsCbr(MediaCodec codec) {
        try {
            MediaCodecInfo.CodecCapabilities caps=codec.getCodecInfo().getCapabilitiesForType("video/avc");
            MediaCodecInfo.EncoderCapabilities encoder=caps.getEncoderCapabilities();
            return encoder!=null && encoder.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
        } catch(Exception e) {return false;}
    }

    /** Re-assert the target bitrate at runtime; some devices drift back to a default. */
    private static void applyEncoderBitrate(MediaCodec codec,int bitrate) {
        try {
            Bundle params=new Bundle();
            params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE,bitrate);
            codec.setParameters(params);
        } catch(Exception ignored) {}
    }

    /**
     * Configure an H.264 encoder for one canvas size.
     *
     * <p>The OpenGL surface path is preferred; a device that refuses it falls back to the
     * flexible YUV input path. When both fail the exception reaches the caller, which then
     * tries the next canvas size instead of killing the session.
     */
    private EncoderSetup configureEncoder(int width,int height,int bitrate,int fps) throws Exception {
        MediaFormat format=MediaFormat.createVideoFormat("video/avc",width,height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE,bitrate);format.setInteger(MediaFormat.KEY_FRAME_RATE,fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL,1);
        format.setInteger(MediaFormat.KEY_PRIORITY,0);
        format.setInteger(MediaFormat.KEY_LATENCY,1); // Encoder hint; actual support is device dependent.
        if(Build.VERSION.SDK_INT>=29)format.setInteger(MediaFormat.KEY_MAX_B_FRAMES,0);
        format.setInteger(MediaFormat.KEY_PROFILE,MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
        int level=Math.max(profile.avcLevel(),StreamProfile.avcLevel(width,height,fps));
        format.setInteger(MediaFormat.KEY_LEVEL,level==30?MediaCodecInfo.CodecProfileLevel.AVCLevel3:level==31?MediaCodecInfo.CodecProfileLevel.AVCLevel31:MediaCodecInfo.CodecProfileLevel.AVCLevel4);
        String name=new MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format);
        MediaCodec codec=null;GpuEncoderSurface gpu=null;boolean cbr=false;
        try {
            if(name==null)throw new IllegalStateException("没有Surface H.264编码器");
            codec=MediaCodec.createByCodecName(name);
            // v7: lock the bitrate. KEY_BITRATE_MODE is only set when the encoder reports
            // CBR support, otherwise configure() would fail on devices without it and the
            // session would fall through every canvas candidate.
            cbr=supportsCbr(codec);
            if(cbr)format.setInteger(MediaFormat.KEY_BITRATE_MODE,MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            codec.configure(format,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE);
            gpu=new GpuEncoderSurface(codec.createInputSurface(),width,height);codec.start();
        } catch(Exception e) {
            if(gpu!=null){gpu.close();gpu=null;}
            if(codec!=null){codec.release();codec=null;}
            listener.log("Surface初始化不可用，回退原YUV输入："+e.getMessage());
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            name=new MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format);
            if(name==null)throw new IllegalStateException("手机没有支持此配置的 H.264 编码器");
            codec=MediaCodec.createByCodecName(name);codec.configure(format,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE);codec.start();
        }
        EncoderSetup setup=new EncoderSetup();
        setup.codec=codec;setup.gpu=gpu;setup.name=name;setup.cbr=cbr;
        return setup;
    }

    private void runJpeg() {
        Bitmap bitmap=null;FileOutputStream saved=null;
        NinebotJpegProtocol protocol=new NinebotJpegProtocol(new java.security.SecureRandom().nextInt());
        long timestampBase=new java.security.SecureRandom().nextInt()&0xffffffffL,lastTimestamp=timestampBase;
        long[] packetCount={0},byteCount={0};int frames=0,replies=0,counter=0;
        boolean self=route==null;
        try {
            if(!self){video=socket(5012);control=socket(5013);}
            if(capture!=null)saved=new FileOutputStream(capture);
            bitmap=Bitmap.createBitmap(profile.width(),profile.height(),Bitmap.Config.ARGB_8888);
            Canvas canvas=new Canvas(bitmap);Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
            ByteArrayOutputStream encoded=new ByteArrayOutputStream(32768);
            long began=SystemClock.elapsedRealtime(),nextFrame=began,nextBeat=began+1000,nextStats=began+1000;
            long priorFrames=0,priorAt=began;Map<Integer,Long> probes=new LinkedHashMap<>();
            listener.log("JPEG/RTP："+profile.width()+"×"+profile.height()+" / "+profile.fps()+"FPS / 质量"+profile.jpegQuality()+"；1400字节分片，不使用H.264关键帧重复");
            if(!self)listener.log("UDP "+route.local().getHostAddress()+":5012/5013 → "+route.remote().getHostAddress()+"（已验证P2P路由）");
            while(!stopped && (!self || SystemClock.elapsedRealtime()-began<3000)) {
                long now=SystemClock.elapsedRealtime();
                if(now>=nextFrame) {
                    if(source.draw(canvas,paint,frames)) {
                        encoded.reset();if(!bitmap.compress(Bitmap.CompressFormat.JPEG,profile.jpegQuality(),encoded))throw new IOException("JPEG编码失败");
                        byte[] data=encoded.toByteArray();lastTimestamp=(timestampBase+now-began)&0xffffffffL;
                        if(saved!=null)saved.write(data);
                        protocol.sendFrame(data,lastTimestamp,p->{
                            if(stopped)throw new InterruptedIOException("已停止");
                            if(video!=null)video.send(new DatagramPacket(p,p.length));packetCount[0]++;byteCount[0]+=p.length;
                        });frames++;source.submitted();
                    }
                    nextFrame=FramePacing.nextDeadline(SystemClock.elapsedRealtime(),nextFrame,profile.fps());
                }
                now=SystemClock.elapsedRealtime();
                if(control!=null) {
                    if(now>=nextBeat) {
                        int id=counter++;byte[] p=NinebotJpegProtocol.heartbeat(id);control.send(new DatagramPacket(p,p.length));
                        probes.put(id,now);while(probes.size()>8)probes.remove(probes.keySet().iterator().next());nextBeat=now+1000;
                    }
                    for(int n=0;n<8;n++) {
                        DatagramPacket response=new DatagramPacket(new byte[2048],2048);
                        try{control.receive(response);}catch(SocketTimeoutException e){break;}
                        byte[] p=Arrays.copyOf(response.getData(),response.getLength());int id=NinebotProtocol.heartbeatReply(p);
                        Long sent=probes.remove(id);
                        if(sent!=null){replies++;listener.log("JPEG RTCP #"+id+" 回应，往返 "+(SystemClock.elapsedRealtime()-sent)+"ms");}
                        else listener.log("JPEG RTCP RX "+p.length+"B "+NinebotProtocol.hex(p,48));
                    }
                }
                if(now>=nextStats) {
                    long fresh=source.freshFrames();
                    listener.stats((self?"本机自检":"JPEG发送中")+String.format(Locale.US," · %.1f FPS",(frames-priorFrames)*1000.0/Math.max(1,now-priorAt))+"\nJPEG "+frames+"帧 · RTP "+packetCount[0]+"包 / "+byteCount[0]/1024+"KiB · RTCP回应 "+replies+"次");
                    listener.log("JPEG统计：来源 "+(fresh<0?frames:fresh)+" 帧，编码 "+frames+" 帧，发送 "+packetCount[0]+" 包，回应 "+replies+" 次");
                    priorFrames=frames;priorAt=now;nextStats=now+1000;
                }
                LockSupport.parkNanos(1000000);
            }
            listener.log((self?"JPEG_SELF_TEST_OK":"JPEG发送结束")+"：编码 "+frames+" 帧，RTP "+packetCount[0]+" 包，RTCP回应 "+replies+" 次"+(capture==null?"":"，本机文件="+capture.getName()));
        }catch(Exception e){if(!stopped)listener.log("JPEG会话失败："+e.getClass().getSimpleName()+" / "+e.getMessage());}
        finally {
            if(control!=null){try{byte[] p=protocol.bye(lastTimestamp,System.currentTimeMillis());control.send(new DatagramPacket(p,p.length));}catch(Exception ignored){}control.close();control=null;}
            if(video!=null){video.close();video=null;}if(bitmap!=null)bitmap.recycle();
            if(saved!=null)try{saved.close();}catch(IOException ignored){}source.close();listener.finished();
        }
    }
    private void runTailing() {
        Bitmap bitmap=null;TailingConnection connection=new TailingConnection(context,route,profile,listener);tailing=connection;
        try {
            if(stopped)return;
            connection.start();if(stopped)return;
            bitmap=Bitmap.createBitmap(profile.width(),profile.height(),Bitmap.Config.ARGB_8888);
            Canvas canvas=new Canvas(bitmap);Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
            ByteArrayOutputStream encoded=new ByteArrayOutputStream(32768);
            int frames=0,previous=0;long now=SystemClock.elapsedRealtime(),next=now,at=now,nextLog=now+5000;
            while(!stopped) {
                now=SystemClock.elapsedRealtime();
                if(now>=next) {
                    if(source.draw(canvas,paint,frames)) {
                        encoded.reset();if(!bitmap.compress(Bitmap.CompressFormat.JPEG,profile.jpegQuality(),encoded))throw new IOException("JPEG编码失败");
                        connection.send(encoded.toByteArray());frames++;source.submitted();
                    }
                    next=FramePacing.nextDeadline(SystemClock.elapsedRealtime(),next,profile.fps());
                }
                if(now-at>=1000) {
                    listener.stats(String.format(Locale.US,"台铃会话已就绪 · %.1f FPS\nJPEG %d 帧 · 仪表反馈 %d 次",(frames-previous)*1000.0/(now-at),frames,frames));
                    previous=frames;at=now;
                }
                if(now>=nextLog){listener.log("台铃JPEG累计发送 "+frames+" 帧，仪表有效反馈 "+frames+" 次");nextLog=now+5000;}
                LockSupport.parkNanos(1000000);
            }
        }catch(Exception e){if(!stopped)listener.log("台铃投屏失败："+e.getClass().getSimpleName()+" / "+e.getMessage());}
        finally{connection.close();tailing=null;if(bitmap!=null)bitmap.recycle();source.close();listener.finished();}
    }
    private static void writeYuv(Image image,int[] rgb,int width,int height,byte[] yRow) {
        Image.Plane[] planes=image.getPlanes();
        if(planes.length!=3)throw new IllegalStateException("不是三平面 YUV420 图像");
        ByteBuffer y=planes[0].getBuffer(),u=planes[1].getBuffer(),v=planes[2].getBuffer();
        int y0=y.position(),u0=u.position(),v0=v.position();
        int ys=planes[0].getRowStride(),yp=planes[0].getPixelStride();
        int us=planes[1].getRowStride(),up=planes[1].getPixelStride();
        int vs=planes[2].getRowStride(),vp=planes[2].getPixelStride();
        for(int row=0;row<height;row++) {
          for(int col=0;col<width;col++) {
            int color=rgb[row*width+col],r=(color>>16)&255,g=(color>>8)&255,b=color&255;
            byte luma=(byte)clamp(((66*r+129*g+25*b+128)>>8)+16);
            if(yp==1)yRow[col]=luma;else y.put(y0+row*ys+col*yp,luma);
            if((row&1)==0 && (col&1)==0) {
                int ar=0,ag=0,ab=0;
                for(int dy=0;dy<2;dy++)for(int dx=0;dx<2;dx++){int p=rgb[(row+dy)*width+col+dx];ar+=(p>>16)&255;ag+=(p>>8)&255;ab+=p&255;}
                ar/=4;ag/=4;ab/=4;
                u.put(u0+(row/2)*us+(col/2)*up,(byte)clamp(((-38*ar-74*ag+112*ab+128)>>8)+128));
                v.put(v0+(row/2)*vs+(col/2)*vp,(byte)clamp(((112*ar-94*ag-18*ab+128)>>8)+128));
            }
          }
          if(yp==1){y.position(y0+row*ys);y.put(yRow,0,width);}
        }
    }
    private static int clamp(int n){return Math.max(0,Math.min(255,n));}
}
