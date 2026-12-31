import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { components } from '../../shared/api/generated'
import { RoomAudio } from './room-audio'

class TestPeer {
  static instances: TestPeer[] = []
  connectionState = 'new'
  signalingState = 'stable'
  localDescription: RTCSessionDescriptionInit | null = null
  remoteDescription: RTCSessionDescriptionInit | null = null
  onconnectionstatechange?: () => void
  onicecandidate?: (event: { candidate: { toJSON: () => RTCIceCandidateInit } | null }) => void
  addTrack = vi.fn()
  addIceCandidate = vi.fn()
  close = vi.fn()

  constructor(readonly config: RTCConfiguration) {
    TestPeer.instances.push(this)
  }

  async createOffer(): Promise<RTCSessionDescriptionInit> {
    return { type: 'offer', sdp: 'test-offer' }
  }

  async createAnswer(): Promise<RTCSessionDescriptionInit> {
    return { type: 'answer', sdp: 'test-answer' }
  }

  async setLocalDescription(description: RTCSessionDescriptionInit) {
    this.localDescription = description
    if (description.type === 'offer') this.signalingState = 'have-local-offer'
    this.onicecandidate?.({ candidate: { toJSON: () => ({ candidate: 'test-local', sdpMid: '0', sdpMLineIndex: 0 }) } })
  }

  async setRemoteDescription(description: RTCSessionDescriptionInit) {
    this.remoteDescription = description
  }

  getStats() {
    return Promise.resolve(new Map([
      ['transport', { type: 'transport', selectedCandidatePairId: 'pair' }],
      ['pair', { type: 'candidate-pair', localCandidateId: 'local' }],
      ['local', { type: 'local-candidate', candidateType: 'relay' }],
    ]))
  }
}

const connecting: components['schemas']['Call'] = {
  callId: 'call', roomId: 'room', teacherId: 'teacher', studentId: 'student', state: 'CONNECTING', mediaMode: 'AUDIO',
  handId: null, teacherConnected: false, studentConnected: false, version: 2, expiresAt: '2026-12-11T00:00:20Z',
}
const stream = { getTracks: () => [{ stop: stopTrack }] }
const stopTrack = vi.fn()
const microphone = vi.fn(() => Promise.resolve(stream))

function callbacks() {
  return {
    config: vi.fn(async () => ({
      expiresAt: '2026-12-11T00:10:00Z',
      offererId: 'teacher',
      iceServers: [{ urls: ['turn:example.test:3478'], username: 'short-user', credential: 'short-token' }],
    })),
    send: vi.fn(() => true), remoteAudio: vi.fn(), status: vi.fn(), path: vi.fn(),
    connected: vi.fn(), microphoneUnavailable: vi.fn(),
  }
}

beforeEach(() => {
  vi.useFakeTimers()
  TestPeer.instances = []
  microphone.mockClear()
  stopTrack.mockClear()
  vi.stubGlobal('RTCPeerConnection', TestPeer)
  vi.stubGlobal('navigator', { mediaDevices: { getUserMedia: microphone } })
  vi.stubGlobal('window', { setTimeout, clearTimeout })
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('shared classroom audio', () => {
  it.each(['NotAllowedError', 'NotSupportedError'])('falls back to text once for %s', async name => {
    microphone.mockRejectedValueOnce(new DOMException('unavailable', name))
    const hooks = callbacks()
    const audio = new RoomAudio('teacher', false, hooks)
    audio.setOnline(true)
    audio.setCall(connecting)
    await vi.advanceTimersByTimeAsync(21000)
    expect(hooks.microphoneUnavailable).toHaveBeenCalledExactlyOnceWith('call')
    expect(microphone).toHaveBeenCalledOnce()
    expect(hooks.config).not.toHaveBeenCalled()
    expect(hooks.send).not.toHaveBeenCalled()
    audio.close()
  })

  it('waits for consent, sends the offer before candidates, and keeps connected audio across a WS interruption', async () => {
    const hooks = callbacks()
    const audio = new RoomAudio('teacher', true, hooks)
    audio.setOnline(true)
    audio.setCall({ ...connecting, state: 'INVITED' })
    await vi.advanceTimersByTimeAsync(0)
    expect(microphone).not.toHaveBeenCalled()

    audio.setCall(connecting)
    await vi.advanceTimersByTimeAsync(0)
    const peer = TestPeer.instances[0]
    expect(peer.config.iceTransportPolicy).toBe('relay')
    expect(hooks.send).toHaveBeenNthCalledWith(1, expect.objectContaining({ type: 'rtc.offer' }))
    expect(hooks.send).toHaveBeenNthCalledWith(2, expect.objectContaining({ type: 'rtc.ice' }))

    peer.connectionState = 'connected'
    peer.onconnectionstatechange?.()
    await vi.advanceTimersByTimeAsync(0)
    expect(hooks.connected).toHaveBeenCalledWith('call')
    expect(hooks.path).toHaveBeenLastCalledWith('relay')

    audio.setOnline(false)
    audio.setOnline(true)
    expect(peer.close).not.toHaveBeenCalled()
    expect(hooks.connected).toHaveBeenCalledTimes(2)

    audio.setCall({ ...connecting, mediaMode: 'TEXT', state: 'ACTIVE' })
    expect(peer.close).toHaveBeenCalledOnce()
    expect(stopTrack).toHaveBeenCalledOnce()
    audio.close()
  })

  it('waits for the teacher offer and drains candidates that arrive ahead of the description', async () => {
    const hooks = callbacks()
    const audio = new RoomAudio('student', false, hooks)
    audio.setOnline(true)
    audio.setCall(connecting)
    await vi.advanceTimersByTimeAsync(0)
    expect(TestPeer.instances).toHaveLength(0)

    audio.receive({ msgId: '1', senderId: 'teacher', type: 'rtc.ice', payload: {
      callId: 'call', negotiationId: 'attempt', candidate: 'test-remote', sdpMid: '0', sdpMLineIndex: 0,
    } })
    audio.receive({ msgId: '2', senderId: 'teacher', type: 'rtc.offer', payload: {
      callId: 'call', negotiationId: 'attempt', sdp: 'test-offer',
    } })
    await vi.advanceTimersByTimeAsync(0)

    expect(TestPeer.instances[0].remoteDescription?.sdp).toBe('test-offer')
    expect(TestPeer.instances[0].addIceCandidate).toHaveBeenCalledWith({ candidate: 'test-remote', sdpMid: '0', sdpMLineIndex: 0 })
    expect(hooks.send).toHaveBeenNthCalledWith(1, { type: 'rtc.answer', payload: { callId: 'call', negotiationId: 'attempt', sdp: 'test-answer' } })
    audio.close()
  })
})
