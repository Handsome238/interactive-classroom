import type { components } from '../../shared/api/generated'
import type { IncomingSignal, RtcSignal } from '../../shared/realtime/room-connection'

type Call = components['schemas']['Call']
type RtcConfig = components['schemas']['RtcConfig']
type MediaStatus = 'off' | 'waiting' | 'connecting' | 'connected' | 'reconnecting' | 'unavailable'
export type RtcPath = 'unknown' | 'direct' | 'relay'

type MediaCallbacks = {
  config: (callId: string) => Promise<RtcConfig>
  send: (signal: RtcSignal) => boolean
  remoteAudio: (stream: MediaStream | null) => void
  status: (status: MediaStatus) => void
  path: (path: RtcPath) => void
  connected: (callId: string) => void
  microphoneUnavailable: (callId: string) => void
}

type Peer = {
  connection: RTCPeerConnection
  negotiationId: string
  started: boolean
  candidates: RTCIceCandidateInit[]
}

function isAudio(call: Call | null): call is Call {
  return !!call && call.mediaMode === 'AUDIO' && (call.state === 'CONNECTING' || call.state === 'ACTIVE')
}

function microphoneError(error: unknown): boolean {
  return error instanceof DOMException && ['NotAllowedError', 'NotFoundError', 'NotReadableError', 'NotSupportedError', 'SecurityError'].includes(error.name)
}

export class RoomAudio {
  private call: Call | null = null
  private peer: Peer | null = null
  private stream: MediaStream | null = null
  private requestingMic: Promise<MediaStream> | null = null
  private online = false
  private timer: number | undefined
  private offering: string | null = null
  private incoming = Promise.resolve()
  private remoteCandidates = new Map<string, RTCIceCandidateInit[]>()
  private seen = new Set<string>()
  private microphoneBlocked = false

  constructor(
    private readonly userId: string,
    private readonly relayOnly: boolean,
    private readonly callbacks: MediaCallbacks,
  ) {}

  setCall(call: Call | null) {
    const audioCall = isAudio(call) ? call : null
    if (audioCall?.callId !== this.call?.callId) this.reset()
    this.call = audioCall
    if (audioCall && !this.peer && !this.microphoneBlocked) {
      this.callbacks.status(this.online ? 'waiting' : 'reconnecting')
      this.scheduleOffer(0)
    }
  }

  setOnline(online: boolean) {
    this.online = online
    if (!this.call || this.microphoneBlocked) return
    if (this.peer?.connection.connectionState === 'connected') {
      if (online) this.callbacks.connected(this.call.callId)
      return
    }
    if (online) this.scheduleOffer(0)
    else {
      window.clearTimeout(this.timer)
      this.timer = undefined
      this.callbacks.status('reconnecting')
    }
  }

  receive(signal: IncomingSignal) {
    const call = this.call
    if (!call || signal.payload.callId !== call.callId || !this.online) return
    const other = call.teacherId === this.userId ? call.studentId : call.teacherId
    if (signal.senderId !== other || this.seen.has(signal.msgId)) return
    this.seen.add(signal.msgId)
    if (this.seen.size > 256) this.seen.delete(this.seen.values().next().value!)
    this.incoming = this.incoming.then(() => this.applySignal(call, signal)).catch(() => {
      if (!this.matches(call) || this.microphoneBlocked) return
      this.callbacks.status('reconnecting')
      this.scheduleOffer(3000)
    })
  }

  close() {
    this.reset()
    this.call = null
    this.online = false
  }

  private matches(call: Call) {
    return this.call?.callId === call.callId
  }

  private reset() {
    this.closePeer()
    window.clearTimeout(this.timer)
    this.timer = undefined
    this.stream?.getTracks().forEach(track => track.stop())
    this.stream = null
    this.requestingMic = null
    this.offering = null
    this.microphoneBlocked = false
    this.seen.clear()
    this.remoteCandidates.clear()
    this.incoming = Promise.resolve()
    this.callbacks.status('off')
  }

  private closePeer() {
    const existing = this.peer
    this.peer = null
    existing?.connection.close()
    this.callbacks.remoteAudio(null)
    this.callbacks.path('unknown')
  }

  private scheduleOffer(ms: number) {
    if (!this.call || this.call.teacherId !== this.userId || !this.online || this.microphoneBlocked || this.timer !== undefined) return
    this.timer = window.setTimeout(() => {
      this.timer = undefined
      if (!this.call || !this.online || this.peer?.connection.connectionState === 'connected') return
      void this.offer(this.call)
    }, ms)
  }

  private async offer(call: Call) {
    if (this.offering === call.callId) return
    this.offering = call.callId
    try {
      const peer = await this.newPeer(call, crypto.randomUUID())
      if (!peer) return
      const description = await peer.connection.createOffer()
      await peer.connection.setLocalDescription(description)
      if (this.peer !== peer) return
      this.startSignaling(call, peer, 'rtc.offer', peer.connection.localDescription?.sdp)
    } catch {
      if (!this.matches(call) || this.microphoneBlocked) return
      this.callbacks.status('reconnecting')
    } finally {
      if (this.offering === call.callId) this.offering = null
      if (this.matches(call) && this.peer?.connection.connectionState !== 'connected') this.scheduleOffer(5000)
    }
  }

  private async newPeer(call: Call, negotiationId: string): Promise<Peer | null> {
    if (!this.matches(call) || !this.online || this.microphoneBlocked) return null
    this.callbacks.status('connecting')
    let stream: MediaStream
    try {
      stream = await this.getMicrophone(call)
    } catch (error) {
      if (!this.matches(call) || !microphoneError(error)) throw error
      this.microphoneBlocked = true
      this.callbacks.status('unavailable')
      this.callbacks.microphoneUnavailable(call.callId)
      return null
    }
    if (!this.matches(call) || !this.online) return null
    const config = await this.callbacks.config(call.callId)
    if (!this.matches(call) || !this.online) return null
    if (config.offererId !== call.teacherId) throw new Error('连麦配置与通话不一致')

    this.closePeer()
    const connection = new RTCPeerConnection({
      iceServers: config.iceServers.map(ice => ({
        urls: ice.urls,
        username: ice.username ?? undefined,
        credential: ice.credential ?? undefined,
      })),
      iceTransportPolicy: this.relayOnly ? 'relay' : 'all',
    })
    const peer: Peer = { connection, negotiationId, started: false, candidates: [] }
    this.peer = peer
    for (const track of stream.getTracks()) connection.addTrack(track, stream)

    connection.ontrack = ({ track, streams }) => {
      if (this.peer === peer) this.callbacks.remoteAudio(streams[0] ?? new MediaStream([track]))
    }
    connection.onicecandidate = ({ candidate }) => {
      if (this.peer !== peer) return
      const fields = candidate?.toJSON() ?? { candidate: '', sdpMid: null, sdpMLineIndex: null }
      if (peer.started) this.sendCandidate(call, peer, fields)
      else peer.candidates.push(fields)
    }
    connection.onconnectionstatechange = () => {
      if (this.peer !== peer) return
      if (connection.connectionState === 'connected') {
        window.clearTimeout(this.timer)
        this.timer = undefined
        this.callbacks.status('connected')
        this.callbacks.connected(call.callId)
        void this.detectPath(peer)
      } else if (['failed', 'disconnected'].includes(connection.connectionState)) {
        this.callbacks.status('reconnecting')
        this.scheduleOffer(3000)
      }
    }
    return peer
  }

  private getMicrophone(call: Call): Promise<MediaStream> {
    if (this.stream) return Promise.resolve(this.stream)
    if (!navigator.mediaDevices?.getUserMedia || typeof RTCPeerConnection === 'undefined') {
      return Promise.reject(new DOMException('此页面无法使用麦克风', 'NotAllowedError'))
    }
    if (!this.requestingMic) {
      const pending = navigator.mediaDevices.getUserMedia({ audio: true, video: false }).then(stream => {
        if (!this.matches(call)) {
          stream.getTracks().forEach(track => track.stop())
          throw new DOMException('通话已结束', 'AbortError')
        }
        this.stream = stream
        return stream
      }).finally(() => {
        if (this.requestingMic === pending) this.requestingMic = null
      })
      this.requestingMic = pending
    }
    return this.requestingMic
  }

  private async detectPath(peer: Peer) {
    try {
      const stats = await peer.connection.getStats()
      if (this.peer !== peer) return
      const transport = [...stats.values()].find(report => report.type === 'transport' && report.selectedCandidatePairId)
      const pair = transport ? stats.get(transport.selectedCandidatePairId) : [...stats.values()].find(
        report => report.type === 'candidate-pair' && report.nominated && report.state === 'succeeded',
      )
      if (!pair) return
      const local = stats.get(pair.localCandidateId)?.candidateType
      const remote = stats.get(pair.remoteCandidateId)?.candidateType
      if (local || remote) this.callbacks.path(local === 'relay' || remote === 'relay' ? 'relay' : 'direct')
    } catch {
      // getStats is optional. Audio continues if candidate information is unavailable.
    }
  }

  private startSignaling(call: Call, peer: Peer, type: 'rtc.offer' | 'rtc.answer', sdp: string | undefined) {
    if (!sdp || !this.callbacks.send({ type, payload: { callId: call.callId, negotiationId: peer.negotiationId, sdp } })) return
    peer.started = true
    for (const fields of peer.candidates) this.sendCandidate(call, peer, fields)
    peer.candidates = []
  }

  private sendCandidate(call: Call, peer: Peer, fields: RTCIceCandidateInit) {
    this.callbacks.send({ type: 'rtc.ice', payload: {
      callId: call.callId, negotiationId: peer.negotiationId,
      candidate: fields.candidate ?? '', sdpMid: fields.sdpMid ?? null, sdpMLineIndex: fields.sdpMLineIndex ?? null,
    } })
  }

  private async applySignal(call: Call, signal: IncomingSignal) {
    if (!this.matches(call) || !this.online || this.microphoneBlocked) return
    const negotiationId = signal.payload.negotiationId
    if (signal.type === 'rtc.offer' && call.teacherId !== this.userId && 'sdp' in signal.payload) {
      if (this.peer?.negotiationId === negotiationId) return
      const peer = await this.newPeer(call, negotiationId)
      if (!peer) return
      await peer.connection.setRemoteDescription({ type: 'offer', sdp: signal.payload.sdp })
      await this.flushCandidates(peer)
      const answer = await peer.connection.createAnswer()
      await peer.connection.setLocalDescription(answer)
      if (this.peer === peer) this.startSignaling(call, peer, 'rtc.answer', peer.connection.localDescription?.sdp)
      return
    }

    const peer = this.peer
    if (signal.type === 'rtc.answer' && call.teacherId === this.userId && peer?.negotiationId === negotiationId && 'sdp' in signal.payload) {
      if (peer.connection.signalingState !== 'have-local-offer') return
      await peer.connection.setRemoteDescription({ type: 'answer', sdp: signal.payload.sdp })
      await this.flushCandidates(peer)
      if (this.peer === peer && peer.connection.connectionState !== 'connected') {
        window.clearTimeout(this.timer)
        this.timer = undefined
        this.scheduleOffer(7000)
      }
      return
    }

    if (signal.type === 'rtc.ice' && 'candidate' in signal.payload) {
      const { candidate, sdpMid, sdpMLineIndex } = signal.payload
      const fields = { candidate, sdpMid, sdpMLineIndex }
      if (peer?.negotiationId === negotiationId && peer.connection.remoteDescription) {
        await peer.connection.addIceCandidate(candidate ? fields : undefined)
      } else {
        const waiting = this.remoteCandidates.get(negotiationId) ?? []
        if (waiting.length < 128) waiting.push(fields)
        this.remoteCandidates.set(negotiationId, waiting)
        if (this.remoteCandidates.size > 8) this.remoteCandidates.delete(this.remoteCandidates.keys().next().value!)
      }
    }
  }

  private async flushCandidates(peer: Peer) {
    const waiting = this.remoteCandidates.get(peer.negotiationId) ?? []
    this.remoteCandidates.delete(peer.negotiationId)
    for (const fields of waiting) await peer.connection.addIceCandidate(fields.candidate ? fields : undefined)
  }
}
