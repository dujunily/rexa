import React from 'react';
import {claudeBlocked, claudeBox, claudeInbox, cargoInbox, hosts} from './data';
import {AddServer} from './screens/AddServer';
import {Home} from './screens/Home';
import {PaneChat} from './screens/PaneChat';
import {Shade} from './screens/Shade';
import {Terminal} from './screens/Terminal';
import {C, MONO, UI_ALL} from './theme';
import {ClockAt} from './ui/clock';
import {Phone} from './ui/Device';

const Rounded: React.FC<{readonly children: React.ReactNode}> = ({children}) => (
	<div style={{width: '100%', height: '100%', borderRadius: 34, overflow: 'hidden'}}>{children}</div>
);

// Each still freezes the live dots mid-ping so the state reads at a glance.

export const HomeShot: React.FC = () => (
	<ClockAt seconds={0.45}>
		<Rounded>
			<Home inbox={[claudeInbox(), cargoInbox]} hosts={hosts()} />
		</Rounded>
	</ClockAt>
);

export const TerminalShot: React.FC = () => (
	<ClockAt seconds={0.45}>
		<Rounded>
			<Terminal lines={claudeBlocked} box={claudeBox} />
		</Rounded>
	</ClockAt>
);

export const AlertShot: React.FC = () => (
	<ClockAt seconds={0.2}>
		<Rounded>
			<Shade reply="yes, and add a test for it" typing />
		</Rounded>
	</ClockAt>
);

export const AddServerShot: React.FC = () => (
	<ClockAt seconds={0.2}>
		<Rounded>
			<AddServer />
		</Rounded>
	</ClockAt>
);

/** The pane's conversation: the headline feature on its own. */
export const PaneChatShot: React.FC = () => (
	<ClockAt seconds={0.45}>
		<Rounded>
			<PaneChat preview="设置页和许可证页都量过了：胶囊后面的背景就是页面本身，四个页面一致。" />
		</Rounded>
	</ClockAt>
);

/** README banner and social preview: the pitch on the left, two phones on the right. */
export const Hero: React.FC = () => (
	<ClockAt seconds={0.45}>
		<div
			style={{
				width: '100%',
				height: '100%',
				background: 'radial-gradient(120% 150% at 82% 24%, #0d2a1b 0%, #070d09 46%, #040505 100%)',
				position: 'relative',
				overflow: 'hidden',
				fontFamily: UI_ALL,
			}}
		>
			<div style={{position: 'absolute', left: 80, top: 128, width: 550}}>
				<div style={{display: 'flex', alignItems: 'center'}}>
					<div style={{fontSize: 112, fontWeight: 700, color: C.ink, letterSpacing: -2, lineHeight: 1}}>rexa</div>
					<div style={{width: 44, height: 92, background: C.ok, marginLeft: 8}} />
				</div>
				<div style={{fontSize: 38, fontWeight: 500, color: C.ink, marginTop: 30, lineHeight: 1.2}}>
					Your Rex terminals, on Android.
				</div>
				<div style={{fontSize: 23, color: C.muted, marginTop: 18, lineHeight: 1.45}}>
					Every session and agent at a glance — and a pane's conversation as a timeline you can
					answer from the phone, or from the notification.
				</div>
				<div style={{display: 'flex', gap: 10, marginTop: 34, fontFamily: MONO, fontSize: 16}}>
					{['Rust core', 'UniFFI', 'Jetpack Compose'].map((t) => (
						<div key={t} style={{padding: '8px 14px', borderRadius: 10, border: '1px solid #223229', color: '#b8e6c8', background: 'rgba(13,42,27,0.5)'}}>
							{t}
						</div>
					))}
				</div>
			</div>
			<Phone style={{position: 'absolute', left: 660, top: 132, scale: '0.62', transformOrigin: 'top left'}}>
				<Home inbox={[claudeInbox(), cargoInbox]} hosts={hosts()} />
			</Phone>
			{/* The conversation sits in front: its left column of words must stay whole. */}
			<Phone style={{position: 'absolute', left: 878, top: 56, scale: '0.62', transformOrigin: 'top left'}}>
				<PaneChat preview="设置页和许可证页都量过了：胶囊后面的背景就是页面本身，四个页面一致。" />
			</Phone>
		</div>
	</ClockAt>
);
