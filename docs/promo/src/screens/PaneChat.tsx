import React from 'react';
import {interpolate} from 'remotion';
import {C, MONO, UI_ALL} from '../theme';
import {Glyph, LiveDot} from '../ui/Badge';
import {useClock} from '../ui/clock';
import {Screen} from '../ui/Device';
import {ArrowBack, Send} from '../ui/Icons';

/** A folded tool call: one line, with the result under it, as the timeline draws it. */
const ToolRow: React.FC<{readonly call: string; readonly result: string}> = ({call, result}) => (
	<div style={{marginLeft: 22}}>
		<div style={{display: 'flex', alignItems: 'center', gap: 8, fontSize: 13.5, color: C.ink}}>
			<span style={{width: 7, height: 7, borderRadius: 4, background: C.muted, flexShrink: 0}} />
			<span style={{fontWeight: 600}}>{call}</span>
		</div>
		<div style={{marginLeft: 15, marginTop: 2, fontSize: 12, color: C.muted}}>⎿ {result}</div>
	</div>
);

/** The question card: what the agent is asking, with its options, as on the phone. */
const QuestionCard: React.FC<{readonly appear: number}> = ({appear}) => (
	<div
		style={{
			borderRadius: 16,
			background: C.surface,
			border: `1px solid ${C.line}`,
			padding: '12px 14px',
			opacity: appear,
			translate: `0px ${(1 - appear) * 16}px`,
		}}
	>
		<div style={{fontSize: 14.5, fontWeight: 600, color: C.ink, lineHeight: '20px'}}>小白条这块，接下来怎么走？</div>
		{[
			['1', '先灰度到我这台机器'],
			['2', '直接全量发布'],
		].map(([n, label]) => (
			<div key={n} style={{display: 'flex', gap: 10, marginTop: 8, fontSize: 14, color: C.ink}}>
				<span
					style={{
						width: 20,
						height: 20,
						borderRadius: 6,
						background: C.key,
						display: 'flex',
						alignItems: 'center',
						justifyContent: 'center',
						fontFamily: MONO,
						fontSize: 11.5,
						flexShrink: 0,
					}}
				>
					{n}
				</span>
				{label}
			</div>
		))}
	</div>
);

const UserBubble: React.FC<{readonly text: string}> = ({text}) => (
	<div style={{display: 'flex', justifyContent: 'flex-end'}}>
		<div
			style={{
				maxWidth: 300,
				borderRadius: '16px 16px 4px 16px',
				background: C.accent,
				color: '#FFFFFF',
				padding: '8px 12px',
				fontSize: 15,
				lineHeight: '21px',
			}}
		>
			{text}
		</div>
	</div>
);

/** The chips over the composer: the agents working under this one, and the finished count. */
const AgentStrip: React.FC<{readonly appear: number}> = ({appear}) => {
	const t = useClock();
	return (
		<div style={{display: 'flex', gap: 8, opacity: appear, translate: `0px ${(1 - appear) * 12}px`}}>
			<div style={{display: 'flex', alignItems: 'center', gap: 7, height: 28, padding: '0 10px', borderRadius: 14, background: C.key}}>
				<LiveDot state="working" size={7} />
				<span style={{fontSize: 11.5, color: C.ink}}>2 个子代理在跑</span>
			</div>
			<div style={{display: 'flex', alignItems: 'center', gap: 7, height: 28, padding: '0 10px', borderRadius: 14, background: C.key}}>
				<span style={{width: 7, height: 7, borderRadius: 4, background: C.ok, opacity: 0.7 + 0.3 * Math.sin(t * 2)}} />
				<span style={{fontSize: 11.5, color: C.muted}}>11 finished</span>
			</div>
		</div>
	);
};

/** The pane's conversation: a timeline, the agent's question as a card, and the composer. */
export type PaneChatProps = {
	/** Seconds since the rows started rising; large enough (default) shows everything at once. */
	readonly reveal?: number;
	/** The answer being written right now, shown under the spinner line. */
	readonly preview?: string;
	/** 0..1: the question card settling in. */
	readonly question?: number;
	/** 0..1: the sub-agent strip above the composer. */
	readonly strip?: number;
};

export const PaneChat: React.FC<PaneChatProps> = ({reveal = 99, preview, question = 1, strip = 1}) => {
	const t = useClock();
	const rise = (index: number): React.CSSProperties => {
		const p = interpolate(reveal - index * 0.16, [0, 0.45], [0, 1], {extrapolateLeft: 'clamp', extrapolateRight: 'clamp'});
		return {opacity: p, translate: `0px ${(1 - p) * 16}px`};
	};
	const spinner = '✢✳✶✻✽'[Math.floor(t * 6) % 5];
	return (
		<Screen bg={C.bg}>
			<div style={{position: 'absolute', left: 0, right: 0, top: 48, bottom: 0, fontFamily: UI_ALL}}>
				{/* The top bar: back, what this conversation is, the pane's own state and its three controls. */}
				<div style={{height: 56, display: 'flex', alignItems: 'center', padding: '0 4px 0 4px'}}>
					<div style={{width: 40, display: 'flex', justifyContent: 'center'}}>
						<ArrowBack color={C.ink} size={21} />
					</div>
					<div style={{flex: 1, minWidth: 0, paddingRight: 4}}>
						<div style={{fontSize: 15, fontWeight: 600, lineHeight: '20px', color: C.ink, whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis'}}>
							herdr-chat 能力复用
						</div>
						<div style={{fontSize: 11, lineHeight: '16px', color: C.muted, whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis'}}>
							studio · working · Opus 5 · rexa
						</div>
					</div>
					<div style={{width: 38, display: 'flex', justifyContent: 'center', color: C.muted}}>
						<svg width={19} height={19} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth={1.9} strokeLinecap="round" strokeLinejoin="round">
							<path d="M4 7h13l-3-3M20 17H7l3 3" />
						</svg>
					</div>
					<div style={{width: 38, display: 'flex', justifyContent: 'center', fontFamily: MONO, fontSize: 12, fontWeight: 700, color: C.muted}}>{'>_'}</div>
					<div style={{width: 38, display: 'flex', justifyContent: 'center'}}>
						<div style={{width: 19, height: 19, borderRadius: 10, border: `2px solid ${C.danger}`, display: 'flex', alignItems: 'center', justifyContent: 'center'}}>
							<div style={{width: 7, height: 7, borderRadius: 2, background: C.danger}} />
						</div>
					</div>
					<div style={{width: 38, display: 'flex', justifyContent: 'center'}}>
						<div style={{width: 26, height: 26, borderRadius: 7, background: '#2B1F1A', display: 'flex', alignItems: 'center', justifyContent: 'center', position: 'relative'}}>
							<Glyph agent="claude" size={16} />
							<div style={{position: 'absolute', right: -1, bottom: -1, width: 8, height: 8, borderRadius: 4, background: C.ok, border: `1.5px solid ${C.bg}`}} />
						</div>
					</div>
				</div>
				<div style={{height: 1, background: C.line}} />
				<div
					style={{
						position: 'absolute',
						left: 0,
						right: 0,
						top: 57,
						height: 26,
						background: `linear-gradient(${C.bg}, rgba(10,10,11,0))`,
						zIndex: 10,
						pointerEvents: 'none',
					}}
				/>

				{/* The timeline, bottom-anchored; older words run up past the bar. */}
				<div
					style={{
						position: 'absolute',
						left: 0,
						right: 0,
						top: 57,
						bottom: 0,
						display: 'flex',
						flexDirection: 'column',
						justifyContent: 'flex-end',
						gap: 8,
						padding: '0 16px 158px',
						overflow: 'hidden',
					}}
				>
					<div style={{...rise(0), fontSize: 15, lineHeight: '21px', color: C.ink}}>
						三处都改完了：子代理页的 working、返回栈，还有会话缓存的键。
					</div>
					<div style={rise(1)}>
						<ToolRow call="Update(ChatCache.kt)" result="Updated with 6 additions" />
					</div>
					<div style={rise(2)}>
						<UserBubble text="子代理页点进去一直显示 working，先修这个" />
					</div>
					<div style={{...rise(3), fontSize: 15, lineHeight: '21px', color: C.ink}}>
						working 之前复用了主 pane 的 ProgramState；改成跟着这个子代理自己的 meta.finished 走。
					</div>
					<div style={rise(4)}>
						<ToolRow call="Read(PaneChatRoute.kt)" result="Read 42 lines" />
					</div>
					<div style={{...rise(5), fontSize: 15, lineHeight: '21px', color: C.ink}}>
						子代理页现在跟着 meta.finished 走，返回也回到主会话，不再跳首页。
					</div>
					<div style={rise(6)}>
						<ToolRow call="Update(PaneChatRoute.kt)" result="Updated with 3 additions, 1 removal" />
					</div>
					<div style={{...rise(7), fontSize: 15, lineHeight: '21px', color: C.ink}}>
						小白条这块，设置页和许可证页都改成内容铺到胶囊后面，只在末尾留空。四个页面量过像素，一致了。
					</div>
					<div style={rise(8)}>
						<QuestionCard appear={question} />
					</div>
					<div style={rise(9)}>
						<UserBubble text="先灰度，再真机看一遍" />
					</div>
					{/* The answer being written: the spinner line and its live text. */}
					<div style={rise(10)}>
						<div style={{display: 'flex', alignItems: 'center', gap: 8}}>
							<span style={{color: C.muted, fontSize: 13}}>{spinner}</span>
							<span style={{fontSize: 12, color: C.muted}}>{preview ? 'Writing…' : 'Working'}</span>
						</div>
						{preview ? (
							<div style={{marginTop: 4, fontSize: 13, lineHeight: '19px', color: C.muted, fontFamily: UI_ALL}}>{preview}</div>
						) : null}
					</div>
				</div>

				{/* The strip and the composer sit on the screen's bottom; the words pass behind them. */}
				<div style={{position: 'absolute', left: 16, right: 16, bottom: 116}}>
					<AgentStrip appear={strip} />
				</div>
				<div style={{position: 'absolute', left: 12, right: 12, bottom: 32}}>
					<div
						style={{
							height: 60,
							borderRadius: 22,
							background: C.key,
							display: 'flex',
							alignItems: 'center',
							padding: '0 6px',
							gap: 4,
						}}
					>
						<div style={{width: 40, height: 40, display: 'flex', alignItems: 'center', justifyContent: 'center'}}>
							<svg width={19} height={19} viewBox="0 0 24 24" fill="none" stroke={C.muted} strokeWidth={1.8} strokeLinecap="round" strokeLinejoin="round">
								<rect x="3" y="3" width="18" height="18" rx="3" />
								<circle cx="9" cy="9" r="2" />
								<path d="M21 15l-5-5L5 21" />
							</svg>
						</div>
						<div style={{flex: 1, fontSize: 15, color: C.muted, fontFamily: UI_ALL}}>Message the agent…</div>
						<div style={{width: 44, height: 44, borderRadius: 22, background: C.accent, display: 'flex', alignItems: 'center', justifyContent: 'center'}}>
							<Send color="#FFFFFF" size={20} />
						</div>
					</div>
				</div>
			</div>
		</Screen>
	);
};
