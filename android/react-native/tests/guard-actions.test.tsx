import React from 'react';
import {act,fireEvent,render,screen,within} from '@testing-library/react-native';
import {AppState} from 'react-native';
import {ReviewContext,type ReviewState} from '../canonical/review/ReviewContext';
import {initialSession} from '../canonical/review/session';
import type {AppSnapshot} from '../canonical/app/contract';
import type {AppStore} from '../canonical/app/store';

jest.mock('@react-navigation/native',()=>({useNavigation:()=>({navigate:jest.fn(),addListener:()=>()=>{}}),useIsFocused:()=>true}));
jest.mock('../canonical/review/navigation',()=>({useReviewNavigation:()=>({navigate:jest.fn()}),previewNotice:jest.fn()}));
jest.mock('react-native-safe-area-context',()=>require('react-native-safe-area-context/jest/mock').default);
jest.mock('../canonical/specs/NativeLavaReview',()=>({__esModule:true,default:{getGuardAccents:()=>JSON.stringify({original:{light:'#BF4000',dark:'#FF8855'}})}}));
jest.mock('../canonical/specs/LavaDecorationNativeComponent',()=>({__esModule:true,default:require('react-native').View}));
jest.mock('../canonical/review/navigation-scaffold',()=>({...jest.requireActual('../canonical/review/navigation-scaffold'),useReducedMotionPreference:()=>true}));
jest.mock('../canonical/src/GuardianDrawing',()=>({GuardianDrawing:require('react-native').View}));
import {GuardScreen} from '../canonical/review/screens';
import {configurePresentation,localized} from '../canonical/app/presentation';
import {LavaActionButton} from '../canonical/src';

let previousState:typeof AppState.currentState;
beforeEach(()=>{previousState=AppState.currentState;AppState.currentState='active';});
afterEach(()=>{AppState.currentState=previousState;});

const protection:AppSnapshot['protection']={title:'Reconnecting',subtitle:'Lava will retry.',mood:'retrying',status:2,activity:'',rules:12,
  actionLayout:'reconnectAndTurnOff',action:'Reconnect',actionTone:'recovery',canPause:false,paused:false,disabled:false,configuring:false};
function guard(overrides:Partial<AppSnapshot['protection']>={},command:jest.Mock=jest.fn(async()=>null)){
  const tree=(next:Partial<AppSnapshot['protection']>)=>{
    const live={protection:{...protection,...next}} as unknown as AppSnapshot;
    const app={command,getSnapshot:()=>({snapshot:live}),getPresentationAuthority:()=>true,getPresentationHydration:()=>({required:false})} as unknown as AppStore;
    return <ReviewContext.Provider value={{app,live,session:initialSession(),look:'original'} as unknown as ReviewState}><GuardScreen/></ReviewContext.Provider>;
  };
  const view=render(tree(overrides));
  return {command,update:(next:Partial<AppSnapshot['protection']>)=>view.rerender(tree(next)),
    buttons:()=>within(screen.getByTestId('guard.panel')).getAllByRole('button')};
}

test.each(['en','zh-Hant'])('Guard limits the whole panel to one pill, or Reconnect then secondary Turn off, in %s',locale=>{
  configurePresentation({locale,textScales:null});
  try {
    const t=guard();
    expect(t.buttons().map(button=>button.props.accessibilityLabel)).toEqual([localized('Reconnect'),localized('Turn off')]);
    expect(screen.UNSAFE_getAllByType(LavaActionButton).map(control=>[control.props.role,control.props.stablePill])).toEqual([['primary',true],['secondary',undefined]]);
    expect(t.buttons()[1]!.props.accessibilityActions).toBeUndefined();
    // Even an error-toned single action cannot grow a second control.
    t.update({actionLayout:'single',action:'Turn off protection'});
    expect(t.buttons().map(button=>button.props.accessibilityLabel)).toEqual([localized('Turn off protection')]);
  } finally {configurePresentation();}
});

test('Reconnect and Turn off send distinct commands',async()=>{
  const t=guard();
  await act(async()=>fireEvent.press(screen.getByRole('button',{name:'Reconnect'})));
  await act(async()=>fireEvent.press(screen.getByRole('button',{name:'Turn off'})));
  expect(t.command.mock.calls).toEqual([[{type:'protection.toggle',blockedAction:'reconnect'}],[{type:'protection.toggle',blockedAction:'turnOff'}]]);
});

test.each([{disabled:true},{configuring:true}])('Guard locks both controls while %j',state=>{
  const t=guard({canPause:true,...state});
  expect(t.buttons()).toHaveLength(2);
  for(const button of t.buttons()){expect(button).toBeDisabled();fireEvent.press(button);}
  expect(t.command).not.toHaveBeenCalled();
});

test('a stop cannot compete with a Reconnect whose authorization is still pending',async()=>{
  let release!:()=>void;
  const command=jest.fn().mockImplementationOnce(()=>new Promise<void>(resolve=>{release=resolve;})).mockResolvedValue(null);
  guard({},command);
  fireEvent.press(screen.getByRole('button',{name:'Reconnect'}));
  fireEvent.press(screen.getByRole('button',{name:'Turn off'}));
  expect(command.mock.calls).toEqual([[{type:'protection.toggle',blockedAction:'reconnect'}]]);
  await act(async()=>release());
  await act(async()=>fireEvent.press(screen.getByRole('button',{name:'Turn off'})));
  expect(command).toHaveBeenLastCalledWith({type:'protection.toggle',blockedAction:'turnOff'});
});
